package ru.citeck.ecos.history.service

import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.stereotype.Service
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.data.sql.records.refs.DbRecordRefService
import ru.citeck.ecos.history.api.records.HistoryRecordRecordsDao
import ru.citeck.ecos.history.repository.HistoryDocumentMirrorRepo
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.webapp.api.constants.AppName
import ru.citeck.ecos.webapp.api.entity.EntityRef

@Service
class HistoryDocumentAccessService(
    private val recordsService: RecordsService,
    private val dbRecordRefService: DbRecordRefService,
    private val historyDocumentMirrorRepo: HistoryDocumentMirrorRepo
) {

    companion object {
        const val READ_PERMISSION_ATT = "permissions._has.Read?bool!false"
        private val READ_PERMISSION_ATTS = mapOf(READ_PERMISSION_ATT to READ_PERMISSION_ATT)
        private const val MIRROR_LOOKUP_BATCH_SIZE = 500

        private val log = KotlinLogging.logger {}
    }

    fun resolveEffectiveDocumentRef(docRef: EntityRef): EntityRef? {
        if (docRef.isEmpty()) {
            return null
        }
        val id = dbRecordRefService.getIdByEntityRef(docRef)
        if (id < 0L) {
            return null
        }
        val rawEffective = dbRecordRefService.getEntityRefsByIdsMap(listOf(id))[id] ?: return null
        val effective = normalizeIfBlankApp(rawEffective)
        return effective.takeIf { it.isNotEmpty() }
    }

    fun hasReadPermission(docRef: EntityRef): Boolean {
        if (docRef.isEmpty() || isSelfHistoryRecordRef(docRef)) {
            return false
        }
        if (AuthContext.isRunAsSystemOrAdmin()) {
            return true
        }
        return checkReadPermissions(listOf(docRef)).isNotEmpty()
    }

    fun resolveReadableDocumentsWithMirrors(docRefs: Collection<EntityRef>): Set<EntityRef> {
        if (docRefs.isEmpty()) {
            return emptySet()
        }
        if (AuthContext.isRunAsSystemOrAdmin()) {
            return docRefs.filterTo(LinkedHashSet()) { it.isNotEmpty() }
        }

        val candidates = docRefs.filterTo(LinkedHashSet()) { it.isNotEmpty() && !isSelfHistoryRecordRef(it) }
        if (candidates.isEmpty()) {
            return emptySet()
        }

        val mirrorsByDocRef = findMirrorsByDocRef(candidates.toList())
        val refsToCheck = LinkedHashSet<EntityRef>(candidates)
        for (mirrorRefs in mirrorsByDocRef.values) {
            refsToCheck.addAll(mirrorRefs)
        }

        val readableRefs = checkReadPermissions(refsToCheck.toList())
        if (readableRefs.isEmpty()) {
            return emptySet()
        }

        return candidates.filterTo(LinkedHashSet()) { docRef ->
            docRef in readableRefs || mirrorsByDocRef[docRef]?.any { it in readableRefs } == true
        }
    }

    private fun findMirrorsByDocRef(candidates: List<EntityRef>): Map<EntityRef, Set<EntityRef>> {
        val candidateIds = dbRecordRefService.getIdByEntityRefs(candidates)
        val docRefsById = HashMap<Long, MutableList<EntityRef>>(candidates.size)
        for (i in candidates.indices) {
            val id = candidateIds.getOrElse(i) { -1L }
            if (id >= 0L) {
                docRefsById.computeIfAbsent(id) { ArrayList(1) }.add(candidates[i])
            }
        }
        if (docRefsById.isEmpty()) {
            return emptyMap()
        }

        val mirrors = docRefsById.keys.chunked(MIRROR_LOOKUP_BATCH_SIZE).flatMap { chunk ->
            historyDocumentMirrorRepo.findAllByDocumentRefIn(chunk)
        }
        if (mirrors.isEmpty()) {
            return emptyMap()
        }

        val mirrorIds = mirrors.map { it.documentMirrorRef }.filter { it >= 0L }.distinct()
        if (mirrorIds.isEmpty()) {
            return emptyMap()
        }

        val mirrorRefsById = mirrorIds.chunked(MIRROR_LOOKUP_BATCH_SIZE)
            .flatMap { chunk -> dbRecordRefService.getEntityRefsByIdsMap(chunk).entries }
            .associate { it.key to it.value }

        val mirrorIdToRef = HashMap<Long, EntityRef>(mirrorIds.size)
        for (mirrorId in mirrorIds) {
            val rawMirrorRef = mirrorRefsById[mirrorId] ?: EntityRef.EMPTY
            val mirrorRef = normalizeIfBlankApp(rawMirrorRef)
            if (mirrorRef.isNotEmpty() && !isSelfHistoryRecordRef(mirrorRef)) {
                mirrorIdToRef[mirrorId] = mirrorRef
            }
        }
        if (mirrorIdToRef.isEmpty()) {
            return emptyMap()
        }

        val mirrorsByDocRef = HashMap<EntityRef, MutableSet<EntityRef>>()
        for (mirror in mirrors) {
            val mirrorRef = mirrorIdToRef[mirror.documentMirrorRef] ?: continue
            val targetDocs = docRefsById[mirror.documentRef] ?: continue
            for (docRef in targetDocs) {
                mirrorsByDocRef.computeIfAbsent(docRef) { LinkedHashSet() }.add(mirrorRef)
            }
        }
        return mirrorsByDocRef
    }

    private fun checkReadPermissions(refs: List<EntityRef>): Set<EntityRef> {
        if (refs.isEmpty()) {
            return emptySet()
        }
        return try {
            val attsList = recordsService.getAtts(refs, READ_PERMISSION_ATTS)
            val byId = HashMap<EntityRef, Boolean>(attsList.size * 2)
            for (atts in attsList) {
                val canRead = atts.getAtt(READ_PERMISSION_ATT).asBoolean()
                val recId = atts.getId()
                byId[recId] = canRead
                if (recId.getAppName().isEmpty()) {
                    byId[recId.withAppName(AppName.HISTORY)] = canRead
                } else if (recId.getAppName() == AppName.HISTORY) {
                    byId[recId.withAppName("")] = canRead
                }
            }
            refs.filterTo(LinkedHashSet()) { byId[it] == true }
        } catch (e: Exception) {
            log.warn(e) { "Failed to check read permissions for ${refs.size} documents" }
            emptySet()
        }
    }

    private fun normalizeIfBlankApp(ref: EntityRef): EntityRef {
        return if (ref.isNotEmpty() && ref.getAppName().isEmpty()) {
            HistoryRecordServiceImpl.normalizeDocRef(ref.toString())
        } else {
            ref
        }
    }

    private fun isSelfHistoryRecordRef(ref: EntityRef): Boolean {
        val appName = ref.getAppName()
        return (appName == AppName.HISTORY || appName.isEmpty()) &&
            ref.getSourceId() == HistoryRecordRecordsDao.ID
    }
}
