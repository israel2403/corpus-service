package mx.edu.orizaba.nahuatlcorpus.corpus.config

import com.mongodb.client.MongoClient
import mx.edu.orizaba.nahuatlcorpus.corpus.adapters.MongoCorpusStore
import mx.edu.orizaba.nahuatlcorpus.corpus.application.CorpusEvents
import mx.edu.orizaba.nahuatlcorpus.corpus.ports.CorpusStore
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class ProjectionConfiguration {
    @Bean(initMethod = "initialize")
    fun corpusStore(client: MongoClient) = MongoCorpusStore(client)

    @Bean
    fun corpusEvents(store: CorpusStore) = CorpusEvents(store)
}
