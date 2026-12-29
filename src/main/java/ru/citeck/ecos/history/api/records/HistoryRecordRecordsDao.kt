package ru.citeck.ecos.history.api.records

import io.github.oshai.kotlinlogging.KotlinLogging
import lombok.extern.slf4j.Slf4j
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Component
import ru.citeck.ecos.commons.data.DataValue
import ru.citeck.ecos.commons.data.MLText
import ru.citeck.ecos.commons.json.Json
import ru.citeck.ecos.context.lib.auth.AuthContext
import ru.citeck.ecos.context.lib.i18n.I18nContext
import ru.citeck.ecos.history.common.HistorySystemArtifactPerms
import ru.citeck.ecos.history.dto.HistoryRecordDto
import ru.citeck.ecos.history.dto.TaskRole
import ru.citeck.ecos.history.service.HistoryDocumentAccessService
import ru.citeck.ecos.history.service.HistoryRecordService
import ru.citeck.ecos.history.service.HistoryRecordServiceImpl
import ru.citeck.ecos.records2.predicate.PredicateService
import ru.citeck.ecos.records2.predicate.PredicateUtils
import ru.citeck.ecos.records2.predicate.model.AndPredicate
import ru.citeck.ecos.records2.predicate.model.AttributePredicate
import ru.citeck.ecos.records2.predicate.model.Predicate
import ru.citeck.ecos.records2.predicate.model.Predicates
import ru.citeck.ecos.records2.predicate.model.ValuePredicate
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.atts.schema.annotation.AttName
import ru.citeck.ecos.records3.record.dao.AbstractRecordsDao
import ru.citeck.ecos.records3.record.dao.atts.RecordsAttsDao
import ru.citeck.ecos.records3.record.dao.delete.DelStatus
import ru.citeck.ecos.records3.record.dao.delete.RecordsDeleteDao
import ru.citeck.ecos.records3.record.dao.mutate.RecordMutateDtoDao
import ru.citeck.ecos.records3.record.dao.query.RecordsQueryDao
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.records3.record.dao.query.dto.query.SortBy
import ru.citeck.ecos.records3.record.dao.query.dto.res.RecsQueryRes
import ru.citeck.ecos.webapp.api.apps.EcosRemoteWebAppsApi
import ru.citeck.ecos.webapp.api.constants.AppName
import ru.citeck.ecos.webapp.api.entity.EntityRef
import ru.citeck.ecos.webapp.lib.perms.RecordPerms
import java.time.Instant
import java.util.*

@Slf4j
@Component
class HistoryRecordRecordsDao(
    private val historyRecordService: HistoryRecordService,
    private val perms: HistorySystemArtifactPerms,
    private val historyDocumentAccessService: HistoryDocumentAccessService
) : AbstractRecordsDao(),
    RecordsAttsDao,
    RecordsQueryDao,
    RecordMutateDtoDao<HistoryRecordDto>,
    RecordsDeleteDao {

    companion object {
        const val ID = "history-record"
        private val log = KotlinLogging.logger {}

        const val USER_REF_ATT = "userRef"
        const val OWNER_ATT = "owner"

        private const val ATT_CREATION_TIME = "creationTime"
        private const val ATT_ID = "id"

        private val DOCUMENT_ATTS = setOf("document", "documentId")

        private val ATTS_MAPPING = mapOf(
            "_created" to "creationTime",
            "_modified" to "creationTime"
        )
    }

    @Autowired
    private lateinit var remoteApps: EcosRemoteWebAppsApi

    override fun getRecToMutate(recordId: String): HistoryRecordDto {
        if (!AuthContext.isRunAsSystemOrAdmin()) {
            throw AccessDeniedException("Access denied")
        }
        val historyRecord = historyRecordService.getHistoryRecordByEventId(recordId)
        return historyRecord?.let { HistoryRecordDto(it) } ?: HistoryRecordDto()
    }

    override fun saveMutatedRec(record: HistoryRecordDto): String {
        if (!AuthContext.isRunAsSystemOrAdmin()) {
            throw AccessDeniedException("Access denied")
        }
        val entity = historyRecordService.saveOrUpdateRecord(record)
        return entity!!.historyEventId
    }

    override fun delete(recordIds: List<String>): List<DelStatus> {
        if (!AuthContext.isRunAsSystem()) {
            throw AccessDeniedException("Access denied")
        }
        if (recordIds.isEmpty()) {
            return emptyList()
        }
        historyRecordService.deleteByEventIds(recordIds)
        return recordIds.map { DelStatus.OK }
    }

    override fun getRecordsAtts(recordIds: List<String>): List<HistoryRecord?> {
        if (recordIds.isEmpty()) {
            return emptyList()
        }
        val dtosByEventId = historyRecordService.getHistoryRecordsByEventIds(recordIds)
            .associateBy { it.historyEventId }
        if (dtosByEventId.isEmpty()) {
            return List(recordIds.size) { null }
        }

        if (AuthContext.isRunAsSystemOrAdmin()) {
            return recordIds.map { id ->
                dtosByEventId[id]?.let { HistoryRecord(recordsService, it) }
            }
        }

        val normalizedDocByEventId = HashMap<String, EntityRef>(dtosByEventId.size)
        val distinctDocRefs = LinkedHashSet<EntityRef>()
        for ((eventId, dto) in dtosByEventId) {
            if (eventId != null) {
                val docRef = HistoryRecordServiceImpl.normalizeDocRef(dto.documentId)
                normalizedDocByEventId[eventId] = docRef
                if (docRef.isNotEmpty()) {
                    distinctDocRefs.add(docRef)
                }
            }
        }

        val readableDocs = if (distinctDocRefs.isEmpty()) {
            emptySet()
        } else {
            historyDocumentAccessService.resolveReadableDocumentsWithMirrors(distinctDocRefs)
        }

        return recordIds.map { id ->
            val dto = dtosByEventId[id]
            val docRef = normalizedDocByEventId[id]
            if (dto != null && docRef != null && docRef.isNotEmpty() && docRef in readableDocs) {
                HistoryRecord(recordsService, dto)
            } else {
                null
            }
        }
    }

    override fun queryRecords(recsQuery: RecordsQuery): RecsQueryRes<HistoryRecord>? {
        if (recsQuery.language != PredicateService.LANGUAGE_PREDICATE) {
            log.warn { "Unsupported query language '${recsQuery.language}'" }
            return null
        }
        val sort = preProcessSortBy(recsQuery.sortBy)
        val skipCount = recsQuery.page.skipCount.coerceAtLeast(0)
        val maxItems = recsQuery.page.maxItems
        val maxItemsCount = if (maxItems <= 0) {
            1000
        } else {
            maxItems
        }

        val basePredicate = recsQuery.getQuery(Predicate::class.java)
        val predicate = HistoryRecordServiceImpl.mapAndOptimizePredicate(basePredicate) {
            preProcessAttPredicate(it)
        }

        if (PredicateUtils.isAlwaysFalse(predicate)) {
            return emptyQueryResult()
        }

        if (AuthContext.isRunAsSystemOrAdmin()) {
            return executeDirectQuery(predicate, maxItemsCount, skipCount, sort)
        }

        val docRef = extractSingleRequiredDocumentRef(predicate) ?: return emptyQueryResult()
        val effectiveRef = historyDocumentAccessService.resolveEffectiveDocumentRef(docRef)
            ?: return emptyQueryResult()
        if (!historyDocumentAccessService.hasReadPermission(effectiveRef)) {
            return emptyQueryResult()
        }

        return executeDirectQuery(predicate, maxItemsCount, skipCount, sort)
    }

    private fun extractSingleRequiredDocumentRef(predicate: Predicate): EntityRef? {
        var matchedRef: EntityRef? = null
        var valid = true

        fun inspectTopLevel(pred: Predicate) {
            if (!valid) {
                return
            }
            when (pred) {
                is AndPredicate -> pred.getPredicates().forEach { inspectTopLevel(it) }
                is ValuePredicate -> {
                    if (pred.getAttribute() in DOCUMENT_ATTS) {
                        if (pred.getType() != ValuePredicate.Type.EQ || !pred.getValue().isTextual()) {
                            valid = false
                            return
                        }
                        val ref = HistoryRecordServiceImpl.normalizeDocRef(pred.getValue().asText())
                        if (ref.isEmpty() || (matchedRef != null && matchedRef != ref)) {
                            valid = false
                            return
                        }
                        matchedRef = ref
                    }
                }
            }
        }

        inspectTopLevel(predicate)
        val topLevelRef = matchedRef
        if (!valid || topLevelRef == null) {
            return null
        }

        val dto = PredicateUtils.convertToDto(predicate, DocumentFilterDto::class.java, true)
        val nonNullDtoValues = listOf(dto.document, dto.documentId).filter { !it.isNull() }
        if (nonNullDtoValues.isEmpty() || nonNullDtoValues.any { !it.isTextual() }) {
            return null
        }
        val dtoRefs = nonNullDtoValues.map { HistoryRecordServiceImpl.normalizeDocRef(it.asText()) }.distinct()
        return if (dtoRefs.size == 1 && dtoRefs[0] == topLevelRef) {
            topLevelRef
        } else {
            null
        }
    }

    private fun executeDirectQuery(
        predicate: Predicate,
        maxItemsCount: Int,
        skipCount: Int,
        sort: List<SortBy>
    ): RecsQueryRes<HistoryRecord> {
        val historyRecordDtoList = historyRecordService.getAll(maxItemsCount, skipCount, predicate, sort)
        val totalCount = historyRecordService.getCount(predicate)

        val result = RecsQueryRes<HistoryRecord>()
        result.setRecords(historyRecordDtoList.map { HistoryRecord(recordsService, it) })
        result.setTotalCount(totalCount)
        result.setHasMore(totalCount > skipCount.toLong() + historyRecordDtoList.size)
        return result
    }

    private fun emptyQueryResult(): RecsQueryRes<HistoryRecord> {
        val result = RecsQueryRes<HistoryRecord>()
        result.setRecords(emptyList())
        result.setTotalCount(0L)
        result.setHasMore(false)
        return result
    }

    private fun preProcessAttPredicate(predicate: AttributePredicate): Predicate? {
        if (predicate !is ValuePredicate) {
            return predicate
        }

        val attribute = predicate.getAttribute()
        if (attribute in DOCUMENT_ATTS) {
            val predicateType = predicate.getType()
            if (predicateType != ValuePredicate.Type.EQ &&
                predicateType != ValuePredicate.Type.CONTAINS &&
                predicateType != ValuePredicate.Type.LIKE &&
                predicateType != ValuePredicate.Type.IN
            ) {
                return Predicates.alwaysFalse()
            }
            val value = preProcessTxtValuePredicate(predicate.getValue()) {
                val normalized = HistoryRecordServiceImpl.normalizeDocRef(it)
                if (normalized.isEmpty()) null else normalized.toString()
            }
            return prepareValuePredicate(value, predicate, convertContainsLikeToEq = false)
                ?: Predicates.alwaysFalse()
        } else if (attribute == USER_REF_ATT || attribute == OWNER_ATT) {
            val value = preProcessTxtValuePredicate(predicate.getValue()) {
                EntityRef.valueOf(it).getLocalId()
            }
            if (value.isNull() && predicate.getType() == ValuePredicate.Type.IN) {
                return Predicates.alwaysFalse()
            }
            return prepareValuePredicate(value, predicate, convertContainsLikeToEq = true)
        } else if (ATTS_MAPPING[attribute] != null) {
            predicate.setAttribute(ATTS_MAPPING[attribute])
        }

        return predicate
    }

    private fun prepareValuePredicate(
        value: DataValue,
        predicate: ValuePredicate,
        convertContainsLikeToEq: Boolean
    ): ValuePredicate? {
        return if (value.isNull()) {
            null
        } else {
            val copy = predicate.copy<ValuePredicate>()
            copy.setVal(value)
            if (convertContainsLikeToEq) {
                val predicateType = predicate.getType()
                if (ValuePredicate.Type.CONTAINS == predicateType || ValuePredicate.Type.LIKE == predicateType) {
                    copy.setType(ValuePredicate.Type.EQ)
                }
            }
            copy
        }
    }

    private fun preProcessTxtValuePredicate(value: DataValue, action: (String) -> String?): DataValue {
        if (value.isTextual()) {
            return action.invoke(value.asText())?.let { DataValue.createStr(it) } ?: DataValue.NULL
        }
        if (value.isArray()) {
            val res = DataValue.createArr()
            for (arrValue in value) {
                val elem = preProcessTxtValuePredicate(arrValue, action)
                if (!elem.isNull()) {
                    res.add(elem)
                }
            }
            if (res.size() == 0) {
                return DataValue.NULL
            }
            return res
        }
        return DataValue.NULL
    }

    private fun preProcessSortBy(sort: List<SortBy>): List<SortBy> {
        val mapped = if (sort.isEmpty()) {
            listOf(SortBy(ATT_CREATION_TIME, false))
        } else {
            sort.map { sortBy ->
                val mappedAttribute = ATTS_MAPPING[sortBy.attribute] ?: sortBy.attribute
                SortBy(mappedAttribute, sortBy.ascending)
            }
        }
        return if (mapped.any { it.attribute == ATT_ID }) {
            mapped
        } else {
            mapped + SortBy(ATT_ID, false)
        }
    }

    override fun getId() = ID

    inner class HistoryRecord(
        val recordsService: RecordsService,
        @AttName("...")
        val dto: HistoryRecordDto
    ) {
        fun getId(): String {
            return dto.historyEventId ?: ""
        }

        @AttName("?disp")
        fun getDispName(): String {
            return getId()
        }

        fun getEventType(): EventType {
            val type = dto.eventType ?: ""
            return EventType(type)
        }

        fun getComments(): MLText {
            return Json.mapper.read(dto.comments, MLText::class.java) ?: MLText()
        }

        fun getTaskTitle(): MLText {
            return Json.mapper.read(dto.taskTitle, MLText::class.java) ?: MLText()
        }

        fun getTaskRole(): List<MLText> {
            return dto.taskRole?.let { roleData ->
                if (roleData.startsWith("[")) {
                    return Json.mapper.readList(dto.taskRole, TaskRole::class.java).map {
                        it.name
                    }
                } else {
                    return listOf(MLText(roleData))
                }
            } ?: emptyList()
        }

        fun getCreationTime(): Instant? {
            return dto.creationTime?.let { Instant.ofEpochMilli(it) }
        }

        @AttName("_created")
        fun getCreated(): Instant? {
            return dto.creationTime?.let { Instant.ofEpochMilli(it) }
        }

        fun getDocument(): EntityRef {
            return HistoryRecordServiceImpl.normalizeDocRef(dto.documentId)
        }

        fun getTaskOutcomeName(): Any? {
            val name = dto.taskOutcomeName
            if (name.isNullOrBlank()) {
                return dto.taskOutcome
            }
            if (name.startsWith("{")) {
                return Json.mapper.read(name, MLText::class.java) ?: dto.taskOutcome
            }
            return name
        }

        fun getUserRef(): EntityRef {
            val userId = dto.username?.lowercase()
            return EntityRef.create(AppName.EMODEL, "person", userId)
        }

        fun getOwner(): EntityRef {
            val userId = dto.taskCompletedOnBehalfOf?.lowercase() ?: ""
            if (userId.isEmpty()) {
                return EntityRef.EMPTY
            }
            return EntityRef.create(AppName.EMODEL, "person", userId)
        }

        fun getPermissions(): RecordPerms {
            return perms.getPerms(EntityRef.create(AppName.HISTORY, ID, getId()))
        }
    }

    data class EventType(val id: String) {

        companion object {
            const val BUNDLE_NAME = "i18n.document-history"
        }

        private val bundleMap = hashMapOf<Locale, ResourceBundle>()

        fun getBundle(locale: Locale): ResourceBundle {
            if (bundleMap.containsKey(locale)) {
                return bundleMap.get(locale)!!
            }
            val bundle = ResourceBundle.getBundle(BUNDLE_NAME, locale)
            bundleMap[locale] = bundle
            return bundle
        }

        fun getDisplayName(): String {
            return try {
                val result = getBundle(I18nContext.getLocale()).getString(id)
                result ?: id
            } catch (e: Exception) {
                id
            }
        }
    }

    data class OutcomeRequestData(
        var taskType: String? = null,
        val taskDefinitionKey: String? = null,
        val outcome: String
    )

    data class TaskOutcomesLabelQuery(
        val outcomes: List<OutcomeRequestData>
    ) {
        companion object {
            const val LANG = "task-outcome-labels"
        }
    }

    data class DocumentFilterDto(
        var document: DataValue = DataValue.NULL,
        var documentId: DataValue = DataValue.NULL
    )

    data class PredicateDto(
        var document: EntityRef? = null,
        var eventType: Set<String>? = null
    )

    data class AlfHistoryQuery(
        val local: Boolean,
        val nodeRef: String
    ) {
        companion object {
            const val LANG = "document"
        }
    }

    data class AlfHistoryRecordAtts(
        @AttName("event:taskComment?disp")
        val comments: String? = null,
        @AttName("event:documentVersion?disp")
        val version: String? = null,
        @AttName("event:initiator.cm:userName")
        val userName: String? = null,
        @AttName("event:name?disp")
        val eventType: String? = null,
        @AttName("event:date?disp")
        val creationTime: Instant? = null,
        @AttName("event:taskTitle?disp")
        val taskTitle: String? = null,
        @AttName("event:taskRole?disp")
        val taskRole: String? = null,
        @AttName("event:taskOutcomeTitle?disp")
        val taskOutcomeName: String? = null
    )
}
