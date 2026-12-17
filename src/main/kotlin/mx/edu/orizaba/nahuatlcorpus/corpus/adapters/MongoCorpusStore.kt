package mx.edu.orizaba.nahuatlcorpus.corpus.adapters

import com.mongodb.MongoCommandException
import com.mongodb.ReadConcern
import com.mongodb.TransactionOptions
import com.mongodb.WriteConcern
import com.mongodb.client.ClientSession
import com.mongodb.client.MongoClient
import com.mongodb.client.model.Filters.and
import com.mongodb.client.model.Filters.eq
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes.ascending
import com.mongodb.client.model.Projections.include
import com.mongodb.client.model.ReplaceOptions
import com.mongodb.client.model.Updates.addToSet
import com.mongodb.client.model.CreateCollectionOptions
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.ValidationOptions
import java.util.UUID
import kotlinx.serialization.json.Json
import mx.edu.orizaba.nahuatlcorpus.corpus.domain.*
import mx.edu.orizaba.nahuatlcorpus.corpus.ports.CorpusStore
import mx.edu.orizaba.nahuatlcorpus.corpus.ports.Projection
import org.bson.Document
import org.bson.conversions.Bson

class MongoCorpusStore(private val client: MongoClient) : CorpusStore {
    private val db = client.getDatabase("corpus")
    private val entries = db.getCollection("corpus_entries")
    private val speakers = db.getCollection("speakers")
    private val releases = db.getCollection("releases")
    private val workingStates = db.getCollection("working_contributions")
    private val mapping = db.getCollection("speaker_ids")
    private val processed = db.getCollection("processed_events")
    // All writers take this lock first so a release and an admission cannot each miss the other.
    private val coordination = db.getCollection("projection_coordination")

    fun initialize() {
        val required = listOf("_id", "code", "language", "variant", "kind", "category", "text", "speaker",
            "takes", "review", "provenance", "releases", "admittedAt", "updatedAt")
        try {
            db.createCollection("corpus_entries", CreateCollectionOptions().validationOptions(
                ValidationOptions().validator(Document("\$jsonSchema", Document("required", required))),
            ))
        } catch (error: MongoCommandException) {
            if (error.errorCode != 48) throw error
        }
        entries.createIndex(ascending("variant", "category", "kind"))
        entries.createIndex(ascending("speaker.pseudoId"))
        entries.createIndex(ascending("releases"))
        releases.createIndex(ascending("entryIds"))
        processed.createIndex(ascending("eventId"), IndexOptions().unique(true))
        // Explicit creation keeps transactions usable on a brand-new database.
        listOf(speakers, workingStates, mapping, coordination).forEach { collection ->
            try {
                db.createCollection(collection.namespace.collectionName)
            } catch (error: MongoCommandException) {
                if (error.errorCode != 48) throw error
            }
        }
        coordination.updateOne(eq("_id", "corpus"), Document("\$setOnInsert", Document("version", 0)),
            UpdateOptions().upsert(true))
    }

    override fun process(eventId: String, change: (Projection) -> Unit) {
        client.startSession().use { session ->
            session.withTransaction({
                if (processed.find(session, eq("eventId", eventId)).first() == null) {
                    lock(session)
                    change(MongoProjection(session))
                    processed.insertOne(session, Document("_id", eventId).append("eventId", eventId))
                }
            }, transactionOptions)
        }
    }

    private inner class MongoProjection(private val session: ClientSession) : Projection {
        override fun speakerId(userId: String): String {
            mapping.find(session, eq("_id", userId)).first()?.let { return it.getString("pseudoId") }
            val pseudoId = UUID.randomUUID().toString()
            mapping.insertOne(session, Document("_id", userId).append("pseudoId", pseudoId))
            return pseudoId
        }

        override fun working(id: String): Working =
            workingStates.find(session, eq("_id", id)).first()?.decode<Working>() ?: Working()

        override fun save(id: String, working: Working) {
            workingStates.replaceOne(session, eq("_id", id), encode(id, working), upsert)
            val previous = entries.find(session, eq("_id", id)).first()?.decode<Entry>()
            val memberships = releases.find(session, eq("entryIds", id)).projection(include("_id"))
                .sort(ascending("_id")).map { it.getString("_id") }.toList()
            val entry = working.entry(memberships)
            if (entry == null) {
                if (previous != null) entries.deleteOne(session, eq("_id", id))
            } else {
                entries.replaceOne(session, eq("_id", id), encode(id, entry), upsert)
            }
            listOfNotNull(previous?.speaker?.pseudoId, entry?.speaker?.pseudoId).distinct().forEach(::updateSpeaker)
        }

        private fun updateSpeaker(id: String) {
            val filter = eq("speaker.pseudoId", id)
            val count = entries.countDocuments(session, filter)
            if (count == 0L) {
                speakers.deleteOne(session, eq("_id", id))
            } else {
                val variant = entries.find(session, filter).projection(include("variant")).sort(ascending("variant"))
                    .first()?.getString("variant")
                val document = Document("_id", id).append("sex", null).append("ageGroup", null)
                    .append("variant", variant).append("entries", count)
                speakers.replaceOne(session, eq("_id", id), document, upsert)
            }
        }
    }

    override fun list(filter: EntryFilter, page: PageRequest?): EntryPage = client.startSession().use { session ->
        session.withTransaction({
            val match = filter.query()
            val total = entries.countDocuments(session, match)
            val offset = page?.offset ?: 0L
            val items = if (offset >= total || offset > Int.MAX_VALUE) emptyList() else
                entries.find(session, match).sort(ascending("_id")).skip(offset.toInt()).limit(page?.size ?: 500)
                    .map { it.getString("_id") to it.decode<Entry>() }.toList()
            EntryPage(items, total)
        }, transactionOptions)
    }

    override fun stats(): Stats {
        val dimensions = mapOf("byVariant" to "variant", "byCategory" to "category", "byKind" to "kind",
            "bySex" to "speaker.sex", "byAgeGroup" to "speaker.ageGroup")
        val facets = Document()
        dimensions.forEach { (key, path) ->
            facets[key] = listOf(Document("\$group", Document("_id", "$" + path).append("count", Document("\$sum", 1))),
                Document("\$sort", Document("_id", 1)))
        }
        facets["totals"] = listOf(Document("\$group", Document("_id", null).append("entries", Document("\$sum", 1))
            .append("takes", Document("\$sum", Document("\$size", "\$takes")))))
        facets["speakers"] = listOf(Document("\$group", Document("_id", "\$speaker.pseudoId")), Document("\$count", "count"))
        val row = entries.aggregate(listOf(Document("\$facet", facets))).first() ?: Document()
        fun rows(name: String) = row.getList(name, Document::class.java).orEmpty()
        fun Document?.count(name: String) = (this?.get(name) as? Number)?.toLong() ?: 0
        fun counts(name: String) = rows(name).map { BucketCount(it.getString("_id"), it.count("count")) }
        val totals = rows("totals").firstOrNull()
        return Stats(Totals(totals.count("entries"), totals.count("takes"), rows("speakers").firstOrNull().count("count")),
            counts("byVariant"), counts("byCategory"), counts("byKind"), counts("bySex"), counts("byAgeGroup"))
    }

    // withTransaction cannot return null, so "already exists" is an empty Optional.
    override fun freeze(id: String, filter: EntryFilter, at: String): Release? = client.startSession().use { session ->
        session.withTransaction({
            lock(session)
            if (releases.find(session, eq("_id", id)).first() != null) return@withTransaction java.util.Optional.empty<Release>()
            val match = filter.query()
            val ids = entries.find(session, match).projection(include("_id")).sort(ascending("_id"))
                .map { it.getString("_id") }.toList()
            val release = Release(at, ids.size, filter, ids)
            releases.insertOne(session, encode(id, release))
            entries.updateMany(session, match, addToSet("releases", id))
            java.util.Optional.of(release)
        }, transactionOptions).orElse(null)
    }

    override fun release(id: String): Release? = releases.find(eq("_id", id)).first()?.decode<Release>()

    private fun lock(session: ClientSession) {
        coordination.updateOne(session, eq("_id", "corpus"), Document("\$inc", Document("version", 1L)))
    }

    private fun EntryFilter.query(): Bson {
        val terms = listOfNotNull(variant?.let { eq("variant", it) }, category?.let { eq("category", it) },
            kind?.let { eq("kind", it) }, release?.let { eq("releases", it) })
        return if (terms.isEmpty()) Document() else and(terms)
    }

    private companion object {
        val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
        val transactionOptions: TransactionOptions = TransactionOptions.builder()
            .readConcern(ReadConcern.SNAPSHOT).writeConcern(WriteConcern.MAJORITY).build()
        val upsert = ReplaceOptions().upsert(true)
        inline fun <reified T> Document.decode(): T = json.decodeFromString(toJson())
        inline fun <reified T> encode(id: String, value: T): Document =
            Document.parse(json.encodeToString(value)).append("_id", id)
    }
}
