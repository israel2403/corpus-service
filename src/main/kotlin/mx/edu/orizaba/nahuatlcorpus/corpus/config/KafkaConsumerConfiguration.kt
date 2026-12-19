package mx.edu.orizaba.nahuatlcorpus.corpus.config

import mx.edu.orizaba.nahuatlcorpus.corpus.adapters.KafkaCorpusConsumer
import mx.edu.orizaba.nahuatlcorpus.corpus.application.CorpusEvents
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.serialization.StringDeserializer
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.Scheduled

@ConfigurationProperties("corpus.kafka")
class KafkaCorpusProperties(
    val bootstrap: String,
    val username: String,
    val password: String,
    val caPath: String,
    val retryMs: Long = 2_000,
) {
    init {
        require(listOf(bootstrap, username, password, caPath).none(String::isBlank))
        require(retryMs in 1..300_000)
    }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "corpus.kafka", name = ["enabled"], havingValue = "true")
@EnableConfigurationProperties(KafkaCorpusProperties::class)
class KafkaConsumerConfiguration {
    @Bean(destroyMethod = "close")
    fun kafkaCorpusConsumer(properties: KafkaCorpusProperties, events: CorpusEvents):
        KafkaCorpusConsumer {
        val consumer = KafkaConsumer(
            mapOf(
                "bootstrap.servers" to properties.bootstrap,
                "group.id" to "corpus",
                "security.protocol" to "SASL_SSL",
                "sasl.mechanism" to "SCRAM-SHA-512",
                "sasl.jaas.config" to scramLogin(properties.username, properties.password),
                "ssl.truststore.type" to "PEM",
                "ssl.truststore.location" to properties.caPath,
                "auto.offset.reset" to "earliest",
                "enable.auto.commit" to false,
                "isolation.level" to "read_committed",
                "max.poll.records" to 1,
            ), StringDeserializer(), StringDeserializer(),
        )
        return KafkaCorpusConsumer(consumer, corpusTopics, events, properties.retryMs)
    }

    @Bean
    fun kafkaConsumerSchedule(consumer: KafkaCorpusConsumer) = KafkaConsumerSchedule(consumer)
}

class KafkaConsumerSchedule(private val consumer: KafkaCorpusConsumer) {
    @Scheduled(fixedDelayString = "\${corpus.kafka.interval:100ms}")
    fun poll() = consumer.poll()
}

private fun scramLogin(username: String, password: String): String {
    fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    return "org.apache.kafka.common.security.scram.ScramLoginModule required " +
        "username=${quote(username)} password=${quote(password)};"
}

internal val corpusTopics = listOf("recording.contributions", "review.verdicts", "identity.users", "audio.cleaned")
