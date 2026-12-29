package ru.citeck.ecos.history.converter

import org.springframework.stereotype.Component
import ru.citeck.ecos.commons.json.Json
import ru.citeck.ecos.data.sql.records.refs.DbRecordRefService
import ru.citeck.ecos.history.domain.HistoryRecordEntity
import ru.citeck.ecos.history.dto.HistoryRecordDto

@Component
class HistoryRecordConverter(
    private val recordRefService: DbRecordRefService
) {

    companion object {
        private const val REF_LOOKUP_BATCH_SIZE = 500
    }

    fun toDto(entity: HistoryRecordEntity): HistoryRecordDto {
        return toDto(listOf(entity)).first()
    }

    fun toDto(sources: List<HistoryRecordEntity>): List<HistoryRecordDto> {
        if (sources.isEmpty()) {
            return emptyList()
        }
        val distinctIds = sources.mapNotNull { it.documentRefId }
            .filter { it > 0L }
            .distinct()
        val refsById = if (distinctIds.isEmpty()) {
            emptyMap()
        } else {
            distinctIds.chunked(REF_LOOKUP_BATCH_SIZE)
                .flatMap { chunk -> recordRefService.getEntityRefsByIdsMap(chunk).entries }
                .associate { it.key to it.value }
        }
        return sources.map { entity ->
            val docRefId = entity.documentRefId
            val docId = if (docRefId != null && docRefId > 0L) {
                refsById[docRefId]?.toString() ?: ""
            } else {
                ""
            }
            toDto(entity, docId)
        }
    }

    private fun toDto(entity: HistoryRecordEntity, documentId: String): HistoryRecordDto {
        val result = HistoryRecordDto()

        result.uuid = entity.id?.toString() ?: "no_uuid"
        result.historyEventId = entity.historyEventId
        result.userId = entity.userId
        result.username = entity.username
        result.comments = entity.comments
        result.version = entity.version
        result.eventType = entity.eventType
        result.creationTime = entity.creationTime?.toEpochMilli() ?: 0L
        result.taskTitle = entity.taskTitle
        result.taskRole = entity.taskRole
        result.taskOutcome = entity.taskOutcome
        result.taskOutcomeName = entity.taskOutcomeName
        result.taskDefinitionKey = entity.taskDefinitionKey
        result.taskType = entity.fullTaskType
        result.taskCompletedOnBehalfOf = entity.taskCompletedOnBehalfOf
        result.documentId = documentId

        return result
    }

    fun toMap(dto: HistoryRecordDto): MutableMap<String, String> {
        val mapType = Json.mapper.getMapType(String::class.java, String::class.java)
        val resultWithNull = Json.mapper.convert<Map<String, String?>>(dto, mapType)
            ?: error("Error while dto-to-map conversion. Dto: $dto")
        val result = HashMap<String, String>()
        for ((k, v) in resultWithNull) {
            if (v != null) {
                result[k] = v
            }
        }
        return result
    }
}
