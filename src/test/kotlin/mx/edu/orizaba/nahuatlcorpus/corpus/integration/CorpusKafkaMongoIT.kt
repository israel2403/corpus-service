package mx.edu.orizaba.nahuatlcorpus.corpus.integration

import com.mongodb.client.MongoClients
import java.time.Duration
import kotlin.test.*
import org.junit.jupiter.api.Test
import mx.edu.orizaba.nahuatlcorpus.corpus.*
import mx.edu.orizaba.nahuatlcorpus.corpus.adapters.KafkaCorpusConsumer
import mx.edu.orizaba.nahuatlcorpus.corpus.adapters.MongoCorpusStore
import mx.edu.orizaba.nahuatlcorpus.corpus.application.CorpusEvents
import mx.edu.orizaba.nahuatlcorpus.corpus.config.corpusTopics
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.*
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.bson.Document
import org.junit.jupiter.api.Timeout
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.kafka.KafkaContainer
import org.testcontainers.mongodb.MongoDBContainer

@Testcontainers
class CorpusKafkaMongoIT {
    @Test
    @Timeout(120)
    fun replayLeavesProjectionUnchangedAndReleaseMembershipStaysFrozen() {
        val config = mapOf("bootstrap.servers" to kafka.bootstrapServers)
        Admin.create(config).use { admin ->
            admin.createTopics(corpusTopics.map { NewTopic(it, 1, 1.toShort()) }).all().get()
        }
        MongoClients.create(mongo.replicaSetUrl).use { client ->
            val store = MongoCorpusStore(client)
            store.initialize()
            store.initialize()
            val db = client.getDatabase("corpus")
            val messages = db.getCollection("processed_events")
            val a = RecordingFixture()
            val b = RecordingFixture(user = a.user, code = 46, category = "saludos", kind = "PHRASE")
            val c = RecordingFixture(code = 47, variant = "other")
            val all = a.messages(1) + b.messages(2) + c.messages(3) + a.cleaned(takeHash)
            val collections = listOf("corpus_entries", "working_contributions", "speaker_ids", "speakers", "processed_events")
            fun snapshot(): Map<String, List<Document>> = collections.associateWith { name ->
                db.getCollection(name).find().sort(Document("_id", 1)).toList()
            }

            KafkaProducer(config, StringSerializer(), StringSerializer()).use { producer ->
                fun publish(events: List<Message>) = events.forEach { producer.send(ProducerRecord(it.topic, it.key, it.value)).get() }
                fun replay(group: String, count: Int) {
                    val consumer = KafkaConsumer(config + mapOf("group.id" to group, "enable.auto.commit" to false,
                        "auto.offset.reset" to "earliest", "max.poll.records" to 1), StringDeserializer(), StringDeserializer())
                    KafkaCorpusConsumer(consumer, corpusTopics, CorpusEvents(store), 50).use { relay ->
                        val deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos()
                        var committed = 0L
                        while (committed < count && System.nanoTime() < deadline) {
                            relay.poll()
                            val assigned = consumer.assignment()
                            if (assigned.size == corpusTopics.size)
                                committed = consumer.committed(assigned).values.sumOf { it?.offset() ?: 0 }
                        }
                        assertEquals(count.toLong(), committed)
                    }
                }

                publish(all)
                replay("corpus-test", all.size)
                assertEquals(all.size.toLong(), messages.countDocuments())
                val original = snapshot()
                val cleanedTake = store.list(EntryFilter(), null).entries.single { it.first == a.id }.second.takes.single()
                assertEquals("s3://cleaned/noisereduce-sg/ab/cd/$takeHash.wav", cleanedTake.cleaned?.uri)
                replay("corpus-replay", all.size)
                assertEquals(original, snapshot())

                val failedEvent = uuid()
                val failedUser = uuid()
                assertFailsWith<IllegalStateException> {
                    store.process(failedEvent) { projection ->
                        projection.speakerId(failedUser)
                        error("Projection write failed")
                    }
                }
                assertEquals(original, snapshot())

                val stats = store.stats()
                assertEquals(Totals(3, 6, 2), stats.totals)
                assertEquals(listOf(BucketCount("other", 1), BucketCount("zongolica-ver", 2)), stats.byVariant)
                assertEquals(listOf(BucketCount("naturaleza", 2), BucketCount("saludos", 1)), stats.byCategory)
                assertEquals(listOf(BucketCount("PHRASE", 1), BucketCount("WORD", 2)), stats.byKind)
                assertEquals(listOf(BucketCount(null, 3)), stats.bySex)
                assertEquals(listOf(BucketCount(null, 3)), stats.byAgeGroup)
                val released = assertNotNull(store.freeze("2026.12", EntryFilter(variant = "zongolica-ver"), later))
                assertEquals(listOf(a.id, b.id).sorted(), released.entryIds)
                assertNull(store.freeze("2026.12", EntryFilter(), later))

                publish(listOf(a.delete()))
                replay("corpus-test", all.size + 1)
                assertEquals(released, store.release("2026.12"))
                assertEquals(listOf(b.id), store.list(EntryFilter(release = "2026.12"), null).entries.map { it.first })
                assertEquals(Totals(2, 5, 2), store.stats().totals)
            }
        }
    }

    companion object {
        // CI hosts run the kernel in FIPS mode; Ubuntu's OpenSSL in the image then aborts mongod
        // (the cluster's StatefulSet sets the same variable).
        @Container @JvmField val mongo = MongoDBContainer("mongo:8.0.40-noble").withReplicaSet()
            .withEnv("OPENSSL_FORCE_FIPS_MODE", "0")
        @Container @JvmField val kafka = KafkaContainer("apache/kafka:4.0.0")
    }
}
