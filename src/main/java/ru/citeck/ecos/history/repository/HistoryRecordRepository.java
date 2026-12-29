package ru.citeck.ecos.history.repository;

import org.jetbrains.annotations.Nullable;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import ru.citeck.ecos.history.domain.HistoryRecordEntity;

import java.util.Collection;
import java.util.List;

public interface HistoryRecordRepository extends CrudRepository<HistoryRecordEntity, Long>,
    JpaSpecificationExecutor<HistoryRecordEntity> {

    /**
     * Get all records by document id
     *
     * @param documentId Document id
     * @return List of history records
     */
    @Query("SELECT record FROM " + HistoryRecordEntity.ENTITY_NAME + " as record " +
        "WHERE record." + HistoryRecordEntity.DOCUMENT_REF_ID + " = :documentId " +
        "ORDER BY record." + HistoryRecordEntity.CREATION_TIME)
    List<HistoryRecordEntity> getRecordsByDocumentId(@Param("documentId") long documentId);

    /**
     * Get history record by history event id
     *
     * @param historyEventId History event id
     * @return History record or null
     */
    @Nullable
    @Query("SELECT record FROM " + HistoryRecordEntity.ENTITY_NAME + " as record " +
        "WHERE record." + HistoryRecordEntity.HISTORY_EVENT_ID + " = :historyEventId")
    HistoryRecordEntity getHistoryRecordByHistoryEventId(@Param("historyEventId") String historyEventId);

    /**
     * Get history records by history event ids
     *
     * @param historyEventIds History event ids
     * @return List of history records
     */
    @Query("SELECT record FROM " + HistoryRecordEntity.ENTITY_NAME + " as record " +
        "WHERE record." + HistoryRecordEntity.HISTORY_EVENT_ID + " IN :historyEventIds")
    List<HistoryRecordEntity> findAllByHistoryEventIdIn(@Param("historyEventIds") Collection<String> historyEventIds);

    /**
     * Delete history records by history event ids
     *
     * @param historyEventIds History event ids
     * @return Number of deleted records
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM " + HistoryRecordEntity.ENTITY_NAME + " record " +
        "WHERE record." + HistoryRecordEntity.HISTORY_EVENT_ID + " IN :historyEventIds")
    int deleteByHistoryEventIdIn(@Param("historyEventIds") Collection<String> historyEventIds);
}
