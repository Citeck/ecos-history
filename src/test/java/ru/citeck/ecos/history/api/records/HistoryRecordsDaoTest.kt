package ru.citeck.ecos.history.api.records

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.history.config.HistoryEventListenersConfig
import ru.citeck.ecos.history.repository.HistoryRecordRepository
import ru.citeck.ecos.records2.predicate.model.Predicates
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.dao.delete.DelStatus
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.webapp.api.entity.EntityRef
import ru.citeck.ecos.webapp.lib.spring.test.extension.EcosSpringExtension

@SpringBootTest
@ExtendWith(EcosSpringExtension::class)
class HistoryRecordsDaoTest {

    @Autowired
    lateinit var records: RecordsService

    @Autowired
    lateinit var repo: HistoryRecordRepository

    @Autowired
    lateinit var listenersConfig: HistoryEventListenersConfig

    @BeforeEach
    fun beforeEach() {
        listenersConfig.enabled = true
        repo.deleteAll()
    }

    @AfterEach
    fun afterEach() {
        listenersConfig.enabled = true
        repo.deleteAll()
    }

    @Test
    fun test() {

        val rec = records.create(
            "history-record",
            mapOf(
                "documentId" to "test/test@test",
                "creationTime" to System.currentTimeMillis(),
                "eventType" to "task.assign",
                "userId" to "admin",
                "username" to "admin",
                "comments" to "comments"
            )
        )

        val query = RecordsQuery.create {
            withSourceId("history-record")
        }

        val recs0 = records.query(
            query.copy {
                withQuery(Predicates.`in`("eventType", listOf("task.assign")))
            }
        ).getRecords()
        assertThat(recs0).hasSize(1)
        assertThat(recs0[0]).isEqualTo(rec)

        val recs1 = records.query(
            query.copy {
                withQuery(Predicates.`in`("eventType", listOf("unknown")))
            }
        ).getRecords()
        assertThat(recs1).isEmpty()
    }

    @Test
    fun `delete removes records for system and is idempotent for missing ids`() {
        val rec1 = records.create(
            "history-record",
            mapOf(
                "historyEventId" to "evt-del-1",
                "documentId" to "emodel/doc@1",
                "creationTime" to System.currentTimeMillis(),
                "eventType" to "node.created",
                "userId" to "admin",
                "username" to "admin",
                "comments" to "first"
            )
        )
        val rec2 = records.create(
            "history-record",
            mapOf(
                "historyEventId" to "evt-del-2",
                "documentId" to "emodel/doc@1",
                "creationTime" to System.currentTimeMillis(),
                "eventType" to "node.updated",
                "userId" to "admin",
                "username" to "admin",
                "comments" to "second"
            )
        )

        assertThat(repo.count()).isEqualTo(2)

        val statusSingle = AuthContext.runAsSystem {
            records.delete(rec1)
        }
        assertThat(statusSingle).isEqualTo(DelStatus.OK)
        assertThat(repo.count()).isEqualTo(1)

        val statusBatch = AuthContext.runAsSystem {
            records.delete(listOf(rec2, EntityRef.valueOf("history-record@missing-id")))
        }
        assertThat(statusBatch).containsExactly(DelStatus.OK, DelStatus.OK)
        assertThat(repo.count()).isEqualTo(0)
    }

    @Test
    fun `delete denies admin and regular user`() {
        val rec = records.create(
            "history-record",
            mapOf(
                "historyEventId" to "evt-denied-1",
                "documentId" to "emodel/doc@2",
                "creationTime" to System.currentTimeMillis(),
                "eventType" to "node.created",
                "userId" to "admin",
                "username" to "admin",
                "comments" to "keep"
            )
        )

        assertThatThrownBy {
            AuthContext.runAs("admin", listOf(AuthRole.ADMIN)) {
                records.delete(rec)
            }
        }.isInstanceOf(Exception::class.java)

        assertThatThrownBy {
            AuthContext.runAs("regular-user", listOf(AuthRole.USER)) {
                records.delete(rec)
            }
        }.isInstanceOf(Exception::class.java)

        assertThat(repo.count()).isEqualTo(1)
    }

    @Test
    fun `direct create and delete still work when event listeners are disabled`() {
        listenersConfig.enabled = false

        val rec = records.create(
            "history-record",
            mapOf(
                "historyEventId" to "evt-direct-1",
                "documentId" to "emodel/doc@3",
                "creationTime" to System.currentTimeMillis(),
                "eventType" to "node.created",
                "userId" to "admin",
                "username" to "admin",
                "comments" to "direct write"
            )
        )

        assertThat(repo.count()).isEqualTo(1)

        val delStatus = AuthContext.runAsSystem {
            records.delete(rec)
        }
        assertThat(delStatus).isEqualTo(DelStatus.OK)
        assertThat(repo.count()).isEqualTo(0)
    }
}
