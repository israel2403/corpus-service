package mx.edu.orizaba.nahuatlcorpus.corpus

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableScheduling

@SpringBootApplication
@EnableScheduling
class CorpusServiceApplication

fun main(args: Array<String>) {
    runApplication<CorpusServiceApplication>(*args)
}
