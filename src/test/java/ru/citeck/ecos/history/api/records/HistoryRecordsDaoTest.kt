package ru.citeck.ecos.history.api.records

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.security.access.AccessDeniedException
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.auth.AuthRole
import ru.citeck.ecos.data.sql.records.refs.DbRecordRefService
import ru.citeck.ecos.history.config.HistoryEventListenersConfig
import ru.citeck.ecos.history.converter.HistoryRecordConverter
import ru.citeck.ecos.history.domain.HistoryRecordEntity
import ru.citeck.ecos.history.repository.HistoryDocumentMirrorRepo
import ru.citeck.ecos.history.repository.HistoryRecordRepository
import ru.citeck.ecos.records2.predicate.PredicateService
import ru.citeck.ecos.records2.predicate.model.Predicate
import ru.citeck.ecos.records2.predicate.model.Predicates
import ru.citeck.ecos.records2.predicate.model.ValuePredicate
import ru.citeck.ecos.records2.predicate.model.VoidPredicate
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.atts.value.AttValue
import ru.citeck.ecos.records3.record.dao.AbstractRecordsDao
import ru.citeck.ecos.records3.record.dao.atts.RecordsAttsDao
import ru.citeck.ecos.records3.record.dao.delete.DelStatus
import ru.citeck.ecos.records3.record.dao.query.dto.query.QueryPage
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.records3.record.dao.query.dto.query.SortBy
import ru.citeck.ecos.txn.lib.TxnContext
import ru.citeck.ecos.webapp.api.entity.EntityRef
import ru.citeck.ecos.webapp.lib.spring.test.extension.EcosSpringExtension
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@SpringBootTest
@ExtendWith(EcosSpringExtension::class)
class HistoryRecordsDaoTest {

    @Autowired
    lateinit var records: RecordsService

    @Autowired
    lateinit var repo: HistoryRecordRepository

    @Autowired
    lateinit var mirrorRepo: HistoryDocumentMirrorRepo

    @Autowired
    lateinit var dbRecordRefService: DbRecordRefService

    @Autowired
    lateinit var historyRecordConverter: HistoryRecordConverter

    @Autowired
    lateinit var listenersConfig: HistoryEventListenersConfig

    private val registeredTestDaoIds = mutableListOf<String>()

    @BeforeEach
    fun beforeEach() {
        listenersConfig.enabled = true
        mirrorRepo.deleteAll()
        repo.deleteAll()
    }

    @AfterEach
    fun afterEach() {
        listenersConfig.enabled = true
        for (daoId in registeredTestDaoIds) {
            records.unregister(daoId)
        }
        registeredTestDaoIds.clear()
        mirrorRepo.deleteAll()
        repo.deleteAll()
    }

    private fun registerTestDocDao(
        daoId: String,
        readableByUser: Map<String, Set<String>>,
        failForIds: Set<String> = emptySet(),
        failBatch: Boolean = false
    ): PermissionTestDocDao {
        val dao = PermissionTestDocDao(
            daoId = daoId,
            readableByUser = readableByUser,
            failForIds = failForIds,
            failBatch = failBatch
        )
        records.register(dao)
        registeredTestDaoIds.add(daoId)
        return dao
    }

    private fun createEvent(
        eventId: String,
        documentId: String,
        eventType: String = "node.created",
        comments: String = "comment-$eventId",
        creationTime: Long = System.currentTimeMillis(),
        username: String = "admin"
    ): EntityRef {
        return AuthContext.runAsSystem {
            records.create(
                "history-record",
                mapOf(
                    "historyEventId" to eventId,
                    "documentId" to documentId,
                    "creationTime" to creationTime,
                    "eventType" to eventType,
                    "userId" to username,
                    "username" to username,
                    "comments" to comments
                )
            )
        }
    }

    private fun historyQuery(
        predicate: Predicate = VoidPredicate.INSTANCE,
        maxItems: Int = 100,
        skipCount: Int = 0,
        sortBy: List<SortBy> = emptyList()
    ): RecordsQuery {
        return RecordsQuery.create {
            withSourceId("history-record")
            withLanguage(PredicateService.LANGUAGE_PREDICATE)
            withQuery(predicate)
            withPage(
                QueryPage.create {
                    withMaxItems(maxItems)
                    withSkipCount(skipCount)
                }
            )
            if (sortBy.isNotEmpty()) {
                withSortBy(sortBy)
            }
        }
    }

    private fun assertAccessDenied(action: () -> Unit) {
        assertThatThrownBy { action() }
            .satisfies({ ex ->
                var cur: Throwable? = ex
                var found = false
                while (cur != null) {
                    if (cur is AccessDeniedException) {
                        found = true
                        break
                    }
                    cur = cur.cause
                }
                assertThat(found)
                    .withFailMessage("Expected AccessDeniedException in cause chain, got: %s", ex)
                    .isTrue()
            })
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

    @Test
    fun `non-admin query for readable document supports pagination deterministic order and single perm check`() {
        val docDao = registerTestDocDao(
            daoId = "emodel/doc",
            readableByUser = mapOf("alice" to setOf("read-doc"))
        )
        val baseTime = 1_700_000_000_000L
        val e1 = createEvent("evt-1", "emodel/doc@read-doc", eventType = "node.created", creationTime = baseTime + 1000)
        val e2 = createEvent("evt-2", "emodel/doc@read-doc", eventType = "node.updated", creationTime = baseTime + 2000)
        val e3 = createEvent("evt-3", "emodel/doc@read-doc", eventType = "node.updated", creationTime = baseTime + 3000)
        createEvent("evt-other", "emodel/doc@secret-doc", comments = "secret", creationTime = baseTime + 4000)

        val page1 = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.query(
                historyQuery(Predicates.eq("document", "emodel/doc@read-doc"), maxItems = 2, skipCount = 0)
            )
        }
        assertThat(page1.getRecords()).containsExactly(e3, e2)
        assertThat(page1.getTotalCount()).isEqualTo(3L)
        assertThat(page1.getHasMore()).isTrue()
        assertThat(docDao.batchCalls.get()).isEqualTo(1)
        assertThat(docDao.observedRunAsUsers).containsOnly("alice")
        assertThat(docDao.observedFullUsers).containsOnly("alice")

        val page2 = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.query(
                historyQuery(Predicates.eq("document", "emodel/doc@read-doc"), maxItems = 2, skipCount = 2)
            )
        }
        assertThat(page2.getRecords()).containsExactly(e1)
        assertThat(page2.getTotalCount()).isEqualTo(3L)
        assertThat(page2.getHasMore()).isFalse()

        // Equivalent document + documentId conjuncts with additional eventType filter work cleanly
        val combined = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.query(
                historyQuery(
                    Predicates.and(
                        Predicates.eq("document", "emodel/doc@read-doc"),
                        Predicates.eq("documentId", "emodel/doc@read-doc"),
                        Predicates.eq("eventType", "node.updated")
                    )
                )
            )
        }
        assertThat(combined.getRecords()).containsExactly(e3, e2)
        assertThat(combined.getTotalCount()).isEqualTo(2L)
        assertThat(combined.getHasMore()).isFalse()

        // Deterministic id DESC tie-breaker when creationTime is identical
        val sameTime = 1_700_000_500_000L
        val t1 = createEvent("evt-tie-1", "emodel/doc@read-doc", creationTime = sameTime)
        val t2 = createEvent("evt-tie-2", "emodel/doc@read-doc", creationTime = sameTime)
        val t3 = createEvent("evt-tie-3", "emodel/doc@read-doc", creationTime = sameTime)
        val t4 = createEvent("evt-tie-4", "emodel/doc@read-doc", creationTime = sameTime)

        AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            val tieP1 = records.query(
                historyQuery(Predicates.eq("document", "emodel/doc@read-doc"), maxItems = 2, skipCount = 0)
            )
            val tieP2 = records.query(
                historyQuery(Predicates.eq("document", "emodel/doc@read-doc"), maxItems = 2, skipCount = 2)
            )
            assertThat(tieP1.getRecords()).containsExactly(t4, t3)
            assertThat(tieP1.getTotalCount()).isEqualTo(7L)
            assertThat(tieP1.getHasMore()).isTrue()

            assertThat(tieP2.getRecords()).containsExactly(t2, t1)
            assertThat(tieP2.getTotalCount()).isEqualTo(7L)
            assertThat(tieP2.getHasMore()).isTrue()
        }
    }

    @Test
    fun `non-admin query by inaccessible or unknown document returns empty`() {
        val docDao = registerTestDocDao(
            daoId = "emodel/doc",
            readableByUser = mapOf("alice" to setOf("readable-1"))
        )
        createEvent("evt-sec-1", "emodel/doc@secret-1", comments = "TOP SECRET COMMENT")

        val byDocument = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.query(historyQuery(Predicates.eq("document", "emodel/doc@secret-1")))
        }
        assertThat(byDocument.getRecords()).isEmpty()
        assertThat(byDocument.getTotalCount()).isEqualTo(0L)
        assertThat(byDocument.getHasMore()).isFalse()

        val byDocumentId = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.query(historyQuery(Predicates.eq("documentId", "emodel/doc@secret-1")))
        }
        assertThat(byDocumentId.getRecords()).isEmpty()
        assertThat(byDocumentId.getTotalCount()).isEqualTo(0L)
        assertThat(byDocumentId.getHasMore()).isFalse()
        assertThat(docDao.observedRunAsUsers).containsOnly("alice")

        // Unknown document (not in ed_record_ref) short-circuits without remote permission checks
        docDao.batchCalls.set(0)
        val unknownDoc = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.query(historyQuery(Predicates.eq("document", "emodel/doc@never-existed")))
        }
        assertThat(unknownDoc.getRecords()).isEmpty()
        assertThat(unknownDoc.getTotalCount()).isEqualTo(0L)
        assertThat(docDao.batchCalls.get()).isEqualTo(0)
    }

    @Test
    fun `non-admin rejects unfiltered ambiguous non-EQ and bypass predicates`() {
        val docDao = registerTestDocDao(
            daoId = "emodel/doc",
            readableByUser = mapOf("alice" to setOf("read-1", "read-2"))
        )
        val r1 = createEvent("evt-r1", "emodel/doc@read-1", eventType = "node.created", comments = "public text")
        createEvent("evt-r2", "emodel/doc@read-2", eventType = "node.created", comments = "other public")
        createEvent("evt-sec", "emodel/doc@secret-1", eventType = "node.created", comments = "confidential salary")

        val secretDbId = dbRecordRefService.getIdByEntityRef(EntityRef.valueOf("emodel/doc@secret-1"))
        assertThat(secretDbId).isGreaterThanOrEqualTo(0L)

        val rejectedPredicates = listOf(
            VoidPredicate.INSTANCE,
            Predicates.eq("eventType", "node.created"),
            Predicates.like("document", "emodel/doc@read-1"),
            Predicates.contains("document", "emodel/doc@read-1"),
            Predicates.like("documentId", "emodel/doc@read-1"),
            Predicates.contains("documentId", "emodel/doc@read-1"),
            Predicates.inVals("document", listOf("emodel/doc@read-1")),
            Predicates.inVals("document", listOf("emodel/doc@read-1", "emodel/doc@secret-1")),
            Predicates.inVals("document", emptyList<String>()),
            ValuePredicate("document", ValuePredicate.Type.GT, "emodel/doc@a"),
            Predicates.or(
                Predicates.eq("document", "emodel/doc@read-1"),
                Predicates.eq("document", "emodel/doc@secret-1")
            ),
            Predicates.or(
                Predicates.eq("document", "emodel/doc@read-1"),
                Predicates.eq("eventType", "node.created")
            ),
            Predicates.not(Predicates.eq("document", "emodel/doc@read-1")),
            Predicates.notEq("document", "emodel/doc@read-1"),
            Predicates.and(
                Predicates.not(Predicates.eq("document", "emodel/doc@read-1")),
                Predicates.eq("eventType", "node.created")
            ),
            Predicates.and(
                Predicates.eq("document", "emodel/doc@read-1"),
                Predicates.eq("document", "emodel/doc@read-2")
            ),
            Predicates.and(
                Predicates.eq("document", "emodel/doc@read-1"),
                Predicates.eq("documentId", "emodel/doc@read-2")
            ),
            Predicates.and(
                Predicates.eq("document", "emodel/doc@read-1"),
                Predicates.eq("documentId", "emodel/doc@secret-1")
            ),
            Predicates.and(
                Predicates.eq("document", "emodel/doc@read-1"),
                Predicates.not(Predicates.inVals("documentId", listOf("emodel/doc@a", "emodel/doc@b")))
            ),
            Predicates.eq("documentRefId", secretDbId),
            Predicates.like("comments", "%confidential%"),
            Predicates.empty("document"),
            Predicates.notEmpty("document")
        )

        AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            for (pred in rejectedPredicates) {
                val res = records.query(historyQuery(pred))
                assertThat(res.getRecords())
                    .withFailMessage("Expected empty result for non-admin predicate: %s", pred)
                    .isEmpty()
                assertThat(res.getTotalCount()).isEqualTo(0L)
                assertThat(res.getHasMore()).isFalse()
            }
            // All rejected predicates (including LIKE/CONTAINS and conflicting readable document EQs)
            // must short-circuit before any permission check
            assertThat(docDao.observedBatches).isEmpty()

            // Positive single-doc EQ control confirms permission DAO is invoked and returns r1
            val allowed = records.query(historyQuery(Predicates.eq("document", "emodel/doc@read-1")))
            assertThat(allowed.getRecords()).containsExactly(r1)
            assertThat(allowed.getTotalCount()).isEqualTo(1L)
            assertThat(docDao.observedBatches).containsExactly(listOf("read-1"))
        }

        // Admin still supports LIKE and CONTAINS on document/documentId via prepareDocRefsToSearch
        AuthContext.runAsFull("admin", listOf(AuthRole.ADMIN)) {
            val adminLike = records.query(historyQuery(Predicates.like("document", "emodel/doc@read-1")))
            assertThat(adminLike.getRecords()).containsExactly(r1)
            val adminContains = records.query(historyQuery(Predicates.contains("documentId", "emodel/doc@read-1")))
            assertThat(adminContains.getRecords()).containsExactly(r1)
        }
    }

    @Test
    fun `non-admin getAtt and batch getAtts enforce permissions preserve order and batch checks`() {
        val docDao = registerTestDocDao(
            daoId = "emodel/doc",
            readableByUser = mapOf("alice" to setOf("read-1", "read-2"))
        )
        val r1 = createEvent("evt-r1", "emodel/doc@read-1", comments = "visible-1")
        val r2 = createEvent("evt-r2", "emodel/doc@read-2", comments = "visible-2")
        val s1 = createEvent("evt-s1", "emodel/doc@secret-1", comments = "secret-1")
        val s2 = createEvent("evt-s2", "emodel/doc@secret-2", comments = "secret-2")

        // Single inaccessible -> _notExists=true and no comment leak
        val singleSecret = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.getAtts(s1, listOf("_notExists?bool", "comments?str"))
        }
        assertThat(singleSecret.getAtt("_notExists?bool").asBoolean()).isTrue()
        assertThat(singleSecret.getAtt("comments?str").asText()).isEmpty()

        // Single readable -> _notExists=false and data returned
        val singleReadable = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.getAtts(r1, listOf("_notExists?bool", "comments?str"))
        }
        assertThat(singleReadable.getAtt("_notExists?bool").asBoolean()).isFalse()
        assertThat(singleReadable.getAtt("comments?str").asText()).isEqualTo("visible-1")

        // Batch with mixed readable, inaccessible, missing, duplicate, blank
        docDao.batchCalls.set(0)
        docDao.observedRunAsUsers.clear()
        val missingRef = EntityRef.valueOf("history/history-record@non-existent")
        val blankRef = EntityRef.valueOf("history/history-record@")
        val batchInput = listOf(r1, s1, missingRef, r1, blankRef, r2, s2)

        val batchAtts = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.getAtts(batchInput, listOf("_notExists?bool", "comments?str"))
        }

        assertThat(batchAtts).hasSize(7)
        assertThat(batchAtts[0].getAtt("_notExists?bool").asBoolean()).isFalse()
        assertThat(batchAtts[0].getAtt("comments?str").asText()).isEqualTo("visible-1")
        assertThat(batchAtts[1].getAtt("_notExists?bool").asBoolean()).isTrue()
        assertThat(batchAtts[1].getAtt("comments?str").asText()).isEmpty()
        assertThat(batchAtts[2].getAtt("_notExists?bool").asBoolean()).isTrue()
        assertThat(batchAtts[3].getAtt("_notExists?bool").asBoolean()).isFalse()
        assertThat(batchAtts[3].getAtt("comments?str").asText()).isEqualTo("visible-1")
        assertThat(batchAtts[4].getAtt("_notExists?bool").asBoolean()).isTrue()
        assertThat(batchAtts[5].getAtt("_notExists?bool").asBoolean()).isFalse()
        assertThat(batchAtts[5].getAtt("comments?str").asText()).isEqualTo("visible-2")
        assertThat(batchAtts[6].getAtt("_notExists?bool").asBoolean()).isTrue()
        assertThat(batchAtts[6].getAtt("comments?str").asText()).isEmpty()

        // Proves batched permission check (1 call for all 4 distinct docs, not N+1)
        assertThat(docDao.batchCalls.get()).isEqualTo(1)
        assertThat(docDao.observedRunAsUsers).containsOnly("alice")
    }

    @Test
    fun `legacy alfresco IDs normalize consistently and failing permission checks fail closed`() {
        registerTestDocDao(
            daoId = "alfresco/",
            readableByUser = mapOf(
                "alice" to setOf(
                    "workspace://SpacesStore/legacy-uuid-1",
                    "workspace://SpacesStore/legacy-uuid-2",
                    "workspace://SpacesStore/legacy-uuid-3"
                )
            )
        )
        val emodelDao = registerTestDocDao(
            daoId = "emodel/doc",
            readableByUser = mapOf("alice" to setOf("good-1")),
            failForIds = setOf("broken-single")
        )
        registerTestDocDao(
            daoId = "local-doc",
            readableByUser = mapOf("alice" to setOf("local-1"))
        )

        val eBare = createEvent("evt-leg-1", "legacy-uuid-1", comments = "bare")
        val eWs = createEvent("evt-leg-2", "workspace://SpacesStore/legacy-uuid-2", comments = "ws")
        val eFull = createEvent("evt-leg-3", "alfresco/@workspace://SpacesStore/legacy-uuid-3", comments = "full")
        createEvent("evt-leg-sec", "legacy-secret-uuid", comments = "secret-alf")
        val eLocal = createEvent("evt-local-1", "history/local-doc@local-1", comments = "local-app-doc")

        // Verify HistoryRecord.getDocument() does not double-prefix workspace://SpacesStore/
        val docAttWs = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.getAtt(eWs, "document?id").asText()
        }
        assertThat(docAttWs).isEqualTo("alfresco/@workspace://SpacesStore/legacy-uuid-2")

        // Query with bare UUID, workspace://SpacesStore/, and full alfresco/@workspace://SpacesStore/
        AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            assertThat(records.query(historyQuery(Predicates.eq("document", "legacy-uuid-1"))).getRecords())
                .containsExactly(eBare)
            assertThat(
                records.query(historyQuery(Predicates.eq("document", "workspace://SpacesStore/legacy-uuid-2")))
                    .getRecords()
            ).containsExactly(eWs)
            assertThat(
                records.query(
                    historyQuery(Predicates.eq("document", "alfresco/@workspace://SpacesStore/legacy-uuid-3"))
                ).getRecords()
            ).containsExactly(eFull)
            assertThat(records.query(historyQuery(Predicates.eq("document", "legacy-secret-uuid"))).getRecords())
                .isEmpty()

            // Local-app history/* refs match when RecordsService returns RecordAtts with blank appName
            assertThat(records.query(historyQuery(Predicates.eq("document", "history/local-doc@local-1"))).getRecords())
                .containsExactly(eLocal)
            val localAtts = records.getAtts(eLocal, listOf("_notExists?bool", "comments?str"))
            assertThat(localAtts.getAtt("_notExists?bool").asBoolean()).isFalse()
            assertThat(localAtts.getAtt("comments?str").asText()).isEqualTo("local-app-doc")
        }

        // Replace alfresco/ with a failing DAO -> single getAtts call fails closed on source exception
        records.unregister("alfresco/")
        registeredTestDaoIds.remove("alfresco/")
        registerTestDocDao(
            daoId = "alfresco/",
            readableByUser = emptyMap(),
            failBatch = true
        )

        val eModelGood = createEvent("evt-em-good", "emodel/doc@good-1", comments = "good-emodel")
        val eModelBroken = createEvent("evt-em-broken", "emodel/doc@broken-single", comments = "broken-emodel")

        val singleFailing = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.getAtts(eBare, listOf("_notExists?bool", "comments?str"))
        }
        assertThat(singleFailing.getAtt("_notExists?bool").asBoolean()).isTrue()
        assertThat(singleFailing.getAtt("comments?str").asText()).isEmpty()

        // In a single RecordsService.getAtts call across mixed healthy + failing sources,
        // the source exception propagates and checkReadPermissions fails closed for the batch without leaking records
        val mixedBatch = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.getAtts(listOf(eModelGood, eBare), listOf("_notExists?bool", "comments?str"))
        }
        assertThat(mixedBatch[0].getAtt("_notExists?bool").asBoolean()).isTrue()
        assertThat(mixedBatch[0].getAtt("comments?str").asText()).isEmpty()
        assertThat(mixedBatch[1].getAtt("_notExists?bool").asBoolean()).isTrue()
        assertThat(mixedBatch[1].getAtt("comments?str").asText()).isEmpty()

        // Same-source batch where one ref throws also fails closed cleanly without leaking records
        val failingSameSourceBatch = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.getAtts(listOf(eModelGood, eModelBroken), listOf("_notExists?bool", "comments?str"))
        }
        assertThat(failingSameSourceBatch[0].getAtt("_notExists?bool").asBoolean()).isTrue()
        assertThat(failingSameSourceBatch[0].getAtt("comments?str").asText()).isEmpty()
        assertThat(failingSameSourceBatch[1].getAtt("_notExists?bool").asBoolean()).isTrue()
        assertThat(failingSameSourceBatch[1].getAtt("comments?str").asText()).isEmpty()

        // Healthy source queried without failing refs still succeeds cleanly
        val healthySingle = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.getAtts(eModelGood, listOf("_notExists?bool", "comments?str"))
        }
        assertThat(healthySingle.getAtt("_notExists?bool").asBoolean()).isFalse()
        assertThat(healthySingle.getAtt("comments?str").asText()).isEqualTo("good-emodel")
        assertThat(emodelDao.observedRunAsUsers).containsOnly("alice")
    }

    @Test
    fun `readable document mirror grants access via document filter and getAtts`() {
        val docDao = registerTestDocDao(
            daoId = "emodel/doc",
            readableByUser = mapOf(
                "alice" to setOf("mirror-doc"),
                "bob" to emptySet()
            )
        )
        val mirroredEvt = createEvent("evt-mirrored", "emodel/doc@orig-doc", comments = "mirrored comment")
        val mirrorDirectEvt = createEvent("evt-mirror-direct", "emodel/doc@mirror-doc", comments = "mirror direct")
        AuthContext.runAsSystem {
            records.mutate(
                "create-history-document-mirror@",
                mapOf(
                    "documentMirrorRef" to "emodel/doc@mirror-doc",
                    "documentRef" to "emodel/doc@orig-doc"
                )
            )
        }

        // Alice can read mirror-doc -> sees orig-doc + mirror-doc events via document=mirror-doc and via getAtts
        val aliceByMirror = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.query(historyQuery(Predicates.eq("document", "emodel/doc@mirror-doc")))
        }
        assertThat(aliceByMirror.getRecords()).containsExactlyInAnyOrder(mirroredEvt, mirrorDirectEvt)
        assertThat(aliceByMirror.getTotalCount()).isEqualTo(2L)

        // Batch getAtts containing both mirrorDirectEvt and mirroredEvt reuses direct check (only 1 batch call)
        docDao.batchCalls.set(0)
        docDao.observedBatches.clear()
        val aliceBatchGetAtts = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.getAtts(listOf(mirrorDirectEvt, mirroredEvt), listOf("_notExists?bool", "comments?str"))
        }
        assertThat(aliceBatchGetAtts[0].getAtt("_notExists?bool").asBoolean()).isFalse()
        assertThat(aliceBatchGetAtts[0].getAtt("comments?str").asText()).isEqualTo("mirror direct")
        assertThat(aliceBatchGetAtts[1].getAtt("_notExists?bool").asBoolean()).isFalse()
        assertThat(aliceBatchGetAtts[1].getAtt("comments?str").asText()).isEqualTo("mirrored comment")
        assertThat(docDao.batchCalls.get()).isEqualTo(1)
        assertThat(docDao.observedBatches.flatten()).containsExactlyInAnyOrder("mirror-doc", "orig-doc")

        // Single getAtts on mirroredEvt collects reverse mirror up front and checks both in 1 getAtts call
        docDao.batchCalls.set(0)
        docDao.observedBatches.clear()
        val aliceSingleGetAtts = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.getAtts(mirroredEvt, listOf("_notExists?bool", "comments?str"))
        }
        assertThat(aliceSingleGetAtts.getAtt("_notExists?bool").asBoolean()).isFalse()
        assertThat(aliceSingleGetAtts.getAtt("comments?str").asText()).isEqualTo("mirrored comment")
        assertThat(docDao.batchCalls.get()).isEqualTo(1)
        assertThat(docDao.observedBatches).containsExactly(listOf("orig-doc", "mirror-doc"))

        // Bob cannot read orig-doc or mirror-doc -> denied everywhere
        val bobByMirror = AuthContext.runAsFull("bob", listOf(AuthRole.USER)) {
            records.query(historyQuery(Predicates.eq("document", "emodel/doc@mirror-doc")))
        }
        assertThat(bobByMirror.getRecords()).isEmpty()
        assertThat(bobByMirror.getTotalCount()).isEqualTo(0L)

        val bobGetAtts = AuthContext.runAsFull("bob", listOf(AuthRole.USER)) {
            records.getAtts(mirroredEvt, listOf("_notExists?bool", "comments?str"))
        }
        assertThat(bobGetAtts.getAtt("_notExists?bool").asBoolean()).isTrue()
        assertThat(bobGetAtts.getAtt("comments?str").asText()).isEmpty()
    }

    @Test
    fun `self-referential history record documentId fails closed without recursion`() {
        val selfEvt = createEvent("evt-self-1", "history/history-record@evt-self-1", comments = "self-ref")

        val byDoc = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.query(historyQuery(Predicates.eq("document", "history/history-record@evt-self-1")))
        }
        assertThat(byDoc.getRecords()).isEmpty()
        assertThat(byDoc.getTotalCount()).isEqualTo(0L)

        val direct = AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            records.getAtts(selfEvt, listOf("_notExists?bool", "comments?str"))
        }
        assertThat(direct.getAtt("_notExists?bool").asBoolean()).isTrue()
        assertThat(direct.getAtt("comments?str").asText()).isEmpty()
    }

    @Test
    fun `migrated document ref movedTo checks effective current ref consistently in queryRecords and getAtts`() {
        val oldRef = EntityRef.valueOf("emodel/doc@migrated-old")
        val newRef = EntityRef.valueOf("emodel/doc@migrated-new")
        registerTestDocDao(
            daoId = "emodel/doc",
            readableByUser = mapOf(
                "alice" to setOf("migrated-old"),
                "bob" to setOf("migrated-new")
            )
        )

        val migratedEvt = createEvent("evt-migrated-1", oldRef.toString(), comments = "migrated-history")
        AuthContext.runAsSystem {
            TxnContext.doInNewTxn {
                val userRefId = dbRecordRefService.getOrCreateIdByEntityRef(EntityRef.valueOf("emodel/person@admin"))
                val migrated = dbRecordRefService.migrateRefIfExists(oldRef, newRef, userRefId)
                assertThat(migrated).isTrue()
            }
        }

        // Alice can read ONLY oldRef (NOT newRef) -> denied consistently everywhere
        AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            val eqRes = records.query(historyQuery(Predicates.eq("document", oldRef.toString())))
            assertThat(eqRes.getRecords()).isEmpty()
            assertThat(eqRes.getTotalCount()).isEqualTo(0L)

            val atts = records.getAtts(migratedEvt, listOf("_notExists?bool", "comments?str"))
            assertThat(atts.getAtt("_notExists?bool").asBoolean()).isTrue()
            assertThat(atts.getAtt("comments?str").asText()).isEmpty()
        }

        // Bob can read ONLY newRef (NOT oldRef) -> querying by oldRef resolves to newRef and allows reading
        AuthContext.runAsFull("bob", listOf(AuthRole.USER)) {
            val eqRes = records.query(historyQuery(Predicates.eq("document", oldRef.toString())))
            assertThat(eqRes.getRecords()).containsExactly(migratedEvt)
            assertThat(eqRes.getTotalCount()).isEqualTo(1L)

            val atts = records.getAtts(migratedEvt, listOf("_notExists?bool", "comments?str"))
            assertThat(atts.getAtt("_notExists?bool").asBoolean()).isFalse()
            assertThat(atts.getAtt("comments?str").asText()).isEqualTo("migrated-history")
        }
    }

    @Test
    fun `zero or unknown documentRefId fails closed without crashing converter or DAO`() {
        registerTestDocDao(
            daoId = "emodel/doc",
            readableByUser = mapOf("alice" to setOf("read-good"))
        )
        val goodEvt = createEvent("evt-conv-good", "emodel/doc@read-good", comments = "good")
        val secretEvt = createEvent("evt-conv-secret", "emodel/doc@secret-bad", comments = "secret")

        val zeroEntity = HistoryRecordEntity().apply {
            historyEventId = "evt-conv-zero"
            documentRefId = 0L
            eventType = "node.created"
            comments = "zero-doc-ref"
            creationTime = Instant.now()
            username = "admin"
            userId = "admin"
        }
        val unknownEntity = HistoryRecordEntity().apply {
            historyEventId = "evt-conv-unknown"
            documentRefId = 999_999L
            eventType = "node.created"
            comments = "unknown-doc-ref"
            creationTime = Instant.now()
            username = "admin"
            userId = "admin"
        }
        repo.saveAll(listOf(zeroEntity, unknownEntity))

        // Batch and single converter handle valid, zero, and unknown IDs cleanly without throwing
        val allEntities = repo.findAll().toList()
        val convertedDtos = historyRecordConverter.toDto(allEntities)
        val dtoByEventId = convertedDtos.associateBy { it.historyEventId }
        assertThat(dtoByEventId["evt-conv-good"]?.documentId).isEqualTo("emodel/doc@read-good")
        assertThat(dtoByEventId["evt-conv-zero"]?.documentId).isEqualTo("")
        assertThat(dtoByEventId["evt-conv-unknown"]?.documentId).isEqualTo("")
        assertThat(historyRecordConverter.toDto(zeroEntity).documentId).isEqualTo("")

        val zeroRef = EntityRef.valueOf("history/history-record@evt-conv-zero")
        val unknownRef = EntityRef.valueOf("history/history-record@evt-conv-unknown")

        // Non-admin getAtts must not throw and must fail closed on broken rows
        AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            val batchAtts = records.getAtts(
                listOf(goodEvt, zeroRef, unknownRef, secretEvt),
                listOf("_notExists?bool", "comments?str")
            )
            assertThat(batchAtts).hasSize(4)
            assertThat(batchAtts[0].getAtt("_notExists?bool").asBoolean()).isFalse()
            assertThat(batchAtts[0].getAtt("comments?str").asText()).isEqualTo("good")
            assertThat(batchAtts[1].getAtt("_notExists?bool").asBoolean()).isTrue()
            assertThat(batchAtts[1].getAtt("comments?str").asText()).isEmpty()
            assertThat(batchAtts[2].getAtt("_notExists?bool").asBoolean()).isTrue()
            assertThat(batchAtts[2].getAtt("comments?str").asText()).isEmpty()
            assertThat(batchAtts[3].getAtt("_notExists?bool").asBoolean()).isTrue()
        }

        // Admin can read all rows and query EmptyPredicate / NotEmptyPredicate without crashing
        AuthContext.runAsFull("admin", listOf(AuthRole.ADMIN)) {
            val unfilteredAdmin = records.query(historyQuery())
            assertThat(unfilteredAdmin.getTotalCount()).isEqualTo(4L)

            val emptyDocAdmin = records.query(historyQuery(Predicates.empty("document")))
            assertThat(emptyDocAdmin.getRecords()).isEmpty()

            val notEmptyDocAdmin = records.query(historyQuery(Predicates.notEmpty("document")))
            assertThat(notEmptyDocAdmin.getTotalCount()).isEqualTo(4L)
        }
    }

    @Test
    fun `admin and system retain full read write and predicate boolean semantics while delete stays system-only`() {
        registerTestDocDao(
            daoId = "emodel/doc",
            readableByUser = mapOf("alice" to setOf("doc-a"))
        )
        val baseTime = 1_700_002_000_000L
        val evtA = createEvent(
            "evt-priv-a",
            "emodel/doc@doc-a",
            eventType = "node.created",
            comments = "comment-a",
            creationTime = baseTime + 1000
        )
        val evtSecret = createEvent(
            "evt-priv-secret",
            "emodel/doc@doc-secret",
            eventType = "node.created",
            comments = "secret-admin",
            creationTime = baseTime + 2000
        )

        // Admin reads unfiltered, reads getAtts, creates, and cannot delete
        AuthContext.runAsFull("admin", listOf(AuthRole.ADMIN)) {
            val adminQuery = records.query(historyQuery())
            assertThat(adminQuery.getRecords()).containsExactly(evtSecret, evtA)
            assertThat(adminQuery.getTotalCount()).isEqualTo(2L)

            val adminAtts = records.getAtts(evtSecret, listOf("_notExists?bool", "comments?str"))
            assertThat(adminAtts.getAtt("_notExists?bool").asBoolean()).isFalse()
            assertThat(adminAtts.getAtt("comments?str").asText()).isEqualTo("secret-admin")

            // mapAndOptimizePredicate boolean algebra checks:
            val orUnknown = Predicates.or(
                Predicates.eq("document", "emodel/doc@unknown1"),
                Predicates.eq("document", "emodel/doc@unknown2")
            )
            assertThat(records.query(historyQuery(orUnknown)).getRecords()).isEmpty()
            assertThat(
                records.query(
                    historyQuery(
                        Predicates.or(
                            Predicates.inVals("document", emptyList<String>()),
                            Predicates.inVals("document", emptyList<String>())
                        )
                    )
                ).getRecords()
            ).isEmpty()
            assertThat(
                records.query(
                    historyQuery(Predicates.and(Predicates.eq("eventType", "node.created"), orUnknown))
                ).getRecords()
            ).isEmpty()
            assertThat(records.query(historyQuery(Predicates.not(orUnknown))).getRecords())
                .containsExactly(evtSecret, evtA)

            // OR(document = A, userRef IN []) and OR(document = A, userRef = null) simplify to document = A
            assertThat(
                records.query(
                    historyQuery(
                        Predicates.or(
                            Predicates.eq("document", "emodel/doc@doc-a"),
                            Predicates.inVals("userRef", emptyList<String>())
                        )
                    )
                ).getRecords()
            ).containsExactly(evtA)
            assertThat(
                records.query(
                    historyQuery(
                        Predicates.or(
                            Predicates.eq("document", "emodel/doc@doc-a"),
                            Predicates.inVals("owner", emptyList<String>())
                        )
                    )
                ).getRecords()
            ).containsExactly(evtA)
            assertThat(
                records.query(
                    historyQuery(
                        Predicates.or(
                            Predicates.eq("document", "emodel/doc@doc-a"),
                            ValuePredicate("userRef", ValuePredicate.Type.EQ, null)
                        )
                    )
                ).getRecords()
            ).containsExactly(evtA)
            assertThat(
                records.query(
                    historyQuery(
                        Predicates.and(
                            Predicates.eq("document", "emodel/doc@doc-a"),
                            Predicates.inVals("userRef", emptyList<String>())
                        )
                    )
                ).getRecords()
            ).isEmpty()
            assertThat(
                records.query(historyQuery(Predicates.not(Predicates.inVals("userRef", emptyList<String>()))))
                    .getRecords()
            ).containsExactly(evtSecret, evtA)
        }

        // Non-admin also benefits from OR(document = A, userRef IN [] / null) simplifying to single EQ document = A
        AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
            assertThat(
                records.query(
                    historyQuery(
                        Predicates.or(
                            Predicates.eq("document", "emodel/doc@doc-a"),
                            Predicates.inVals("userRef", emptyList<String>())
                        )
                    )
                ).getRecords()
            ).containsExactly(evtA)
            assertThat(
                records.query(
                    historyQuery(
                        Predicates.or(
                            Predicates.eq("document", "emodel/doc@doc-a"),
                            ValuePredicate("userRef", ValuePredicate.Type.EQ, null)
                        )
                    )
                ).getRecords()
            ).containsExactly(evtA)
            assertThat(
                records.query(
                    historyQuery(
                        Predicates.and(
                            Predicates.eq("document", "emodel/doc@doc-a"),
                            Predicates.inVals("userRef", emptyList<String>())
                        )
                    )
                ).getRecords()
            ).isEmpty()
        }

        val adminCreated = AuthContext.runAsFull("admin", listOf(AuthRole.ADMIN)) {
            records.create(
                "history-record",
                mapOf(
                    "historyEventId" to "evt-admin-created",
                    "documentId" to "emodel/doc@secret-2",
                    "creationTime" to System.currentTimeMillis(),
                    "eventType" to "node.created",
                    "userId" to "admin",
                    "username" to "admin",
                    "comments" to "by-admin"
                )
            )
        }
        assertThat(adminCreated.isNotEmpty()).isTrue()

        assertAccessDenied {
            AuthContext.runAsFull("admin", listOf(AuthRole.ADMIN)) {
                records.delete(adminCreated)
            }
        }

        val sysQuery = AuthContext.runAsSystem {
            records.query(historyQuery())
        }
        assertThat(sysQuery.getTotalCount()).isEqualTo(3L)

        val delRes = AuthContext.runAsSystem {
            records.delete(adminCreated)
        }
        assertThat(delRes).isEqualTo(DelStatus.OK)
    }

    @Test
    fun `non-admin mutation on history-record and create-history-document-mirror throws AccessDeniedException`() {
        val existing = createEvent("evt-mut-1", "emodel/doc@1", comments = "original")

        assertAccessDenied {
            AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
                records.create(
                    "history-record",
                    mapOf(
                        "historyEventId" to "evt-forged",
                        "documentId" to "emodel/doc@1",
                        "creationTime" to System.currentTimeMillis(),
                        "eventType" to "node.created",
                        "userId" to "alice",
                        "username" to "alice",
                        "comments" to "forged"
                    )
                )
            }
        }

        assertAccessDenied {
            AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
                records.mutate(existing, mapOf("comments" to "tampered"))
            }
        }

        assertAccessDenied {
            AuthContext.runAsFull("alice", listOf(AuthRole.USER)) {
                records.mutate(
                    "create-history-document-mirror@",
                    mapOf(
                        "documentMirrorRef" to "emodel/doc@mirror",
                        "documentRef" to "emodel/doc@1"
                    )
                )
            }
        }

        assertThat(repo.count()).isEqualTo(1L)
        assertThat(mirrorRepo.count()).isEqualTo(0L)
        val unchanged = AuthContext.runAsSystem {
            records.getAtt(existing, "comments?str").asText()
        }
        assertThat(unchanged).isEqualTo("original")
    }

    private class PermissionTestDocDao(
        private val daoId: String,
        private val readableByUser: Map<String, Set<String>>,
        private val failForIds: Set<String> = emptySet(),
        private val failBatch: Boolean = false
    ) : AbstractRecordsDao(),
        RecordsAttsDao {

        val batchCalls = AtomicInteger(0)
        val observedBatches = CopyOnWriteArrayList<List<String>>()
        val observedRunAsUsers = CopyOnWriteArrayList<String>()
        val observedFullUsers = CopyOnWriteArrayList<String>()

        override fun getId(): String {
            return daoId
        }

        override fun getRecordsAtts(recordIds: List<String>): List<Any?> {
            batchCalls.incrementAndGet()
            observedBatches.add(recordIds.toList())
            val runAsUser = AuthContext.getCurrentRunAsUser()
            observedRunAsUsers.add(runAsUser)
            observedFullUsers.add(AuthContext.getCurrentUser())

            if (failBatch || recordIds.any { it in failForIds }) {
                throw IllegalStateException("Simulated failure for $daoId: $recordIds")
            }

            val allowedIds = readableByUser[runAsUser] ?: emptySet()
            return recordIds.map { id ->
                TestDocRecord(id = id, canRead = id in allowedIds)
            }
        }
    }

    private class TestDocRecord(
        val id: String,
        private val canRead: Boolean
    ) {
        fun getPermissions(): AttValue {
            return TestPermsAttValue(canRead)
        }
    }

    private class TestPermsAttValue(
        private val canRead: Boolean
    ) : AttValue {
        override fun has(name: String): Boolean {
            return name == "Read" && canRead
        }
    }
}
