package mx.edu.orizaba.nahuatlcorpus.corpus.adapters

import java.time.Duration
import mx.edu.orizaba.nahuatlcorpus.corpus.application.CorpusEvents
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.slf4j.LoggerFactory

class KafkaCorpusConsumer(
    private val consumer: Consumer<String, String>,
    topics: List<String>,
    private val events: CorpusEvents,
    private val retryMs: Long,
) : AutoCloseable {
    private val retryAt = mutableMapOf<TopicPartition, Long>()

    init {
        consumer.subscribe(topics, object : ConsumerRebalanceListener {
            override fun onPartitionsRevoked(partitions: Collection<TopicPartition>) {
                retryAt.keys.removeAll(partitions.toSet())
            }

            override fun onPartitionsAssigned(partitions: Collection<TopicPartition>) = Unit
        })
    }

    @Synchronized
    fun poll() {
        try {
            val ready = retryAt.filterValues { it - System.nanoTime() <= 0 }.keys
            if (ready.isNotEmpty()) {
                consumer.resume(ready)
                retryAt.keys.removeAll(ready)
            }
            for (record in consumer.poll(Duration.ofMillis(500))) process(record)
        } catch (_: Exception) {
            log.warn("Kafka corpus poll failed")
        }
    }

    private fun process(record: ConsumerRecord<String, String>) {
        val partition = TopicPartition(record.topic(), record.partition())
        // The production consumer polls at most one record, but never process later offsets
        // from a partition once a record on it has failed.
        if (partition in retryAt) return

        try {
            events.accept(record.topic(), record.key(), record.value())
            consumer.commitSync(mapOf(partition to OffsetAndMetadata(record.offset() + 1)), Duration.ofSeconds(5))
        } catch (_: Exception) {
            log.warn("Kafka corpus failed: topic={} partition={} offset={}",
                record.topic(), record.partition(), record.offset())
            if (partition in consumer.assignment()) {
                consumer.seek(partition, record.offset())
                consumer.pause(setOf(partition))
                retryAt[partition] = System.nanoTime() + Duration.ofMillis(retryMs).toNanos()
            }
        }
    }

    @Synchronized
    override fun close() = consumer.close(Duration.ofSeconds(5))

    private companion object {
        val log = LoggerFactory.getLogger(KafkaCorpusConsumer::class.java)
    }
}
