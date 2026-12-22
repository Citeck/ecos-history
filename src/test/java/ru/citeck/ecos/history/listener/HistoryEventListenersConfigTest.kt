package ru.citeck.ecos.history.listener

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import ru.citeck.ecos.commons.data.MLText
import ru.citeck.ecos.events2.EventsService
import ru.citeck.ecos.events2.listener.ListenerConfig
import ru.citeck.ecos.events2.type.RecordChangedEvent
import ru.citeck.ecos.events2.type.RecordCreatedEvent
import ru.citeck.ecos.events2.type.RecordStatusChangedEvent
import ru.citeck.ecos.events2.type.RecordTypeChangedEvent
import ru.citeck.ecos.history.config.HistoryEventListenersConfig
import ru.citeck.ecos.history.service.HistoryRecordService
import ru.citeck.ecos.webapp.api.entity.EntityRef
import ru.citeck.ecos.webapp.lib.model.type.registry.EcosTypesRegistry
import java.time.Instant

class HistoryEventListenersConfigTest {

    @Test
    fun `disabled flag suppresses all four event listeners and re-enabling restores recording`() {
        val subscriptions = mutableListOf<ListenerConfig<Any>>()
        val events = Mockito.mock(EventsService::class.java) { call ->
            if (call.method.name == "addListener") {
                subscriptions += ListenerConfig.create(call.getArgument<ListenerConfig.Builder<Any>.() -> Unit>(0))
            }
            null
        }
        val recordedEventTypes = mutableListOf<String>()
        val history = Mockito.mock(HistoryRecordService::class.java) { call ->
            if (call.method.name == "saveOrUpdateRecord" && call.arguments.size == 2) {
                val params = call.getArgument<Map<String, String?>>(1)
                recordedEventTypes += params[HistoryRecordService.EVENT_TYPE] ?: ""
            }
            null
        }
        val config = HistoryEventListenersConfig().apply { enabled = false }

        EcosEventsListener(events, history, Mockito.mock(EcosTypesRegistry::class.java), config).init()
        EcosCommentHistoryEventListener(events, history, config)
        EcosUserTaskHistoryEventsListener(events, history, config)
        ProcDefHistoryEventsListener(events, history, config)

        val now = Instant.parse("2026-12-22T10:00:00Z")
        val docRef = EntityRef.valueOf("emodel/doc@1")

        fun fireSampleEvents() {
            subscriptions.single { it.eventType == RecordCreatedEvent.TYPE }.action.accept(
                EcosEventsListener.RecordCreated(
                    version = null,
                    record = docRef,
                    time = now,
                    user = "user1",
                    isDraft = false,
                    assocs = emptyList(),
                    recordTypeId = "doc",
                    recordDispML = MLText("Doc"),
                    typeAtts = emptyList()
                )
            )
            subscriptions.single { it.eventType == RecordStatusChangedEvent.TYPE }.action.accept(
                EcosEventsListener.StatusChanged(
                    record = docRef,
                    before = EcosEventsListener.StatusValue("draft", MLText("Draft")),
                    after = EcosEventsListener.StatusValue("active", MLText("Active")),
                    time = now,
                    user = "user1"
                )
            )
            subscriptions.single { it.eventType == RecordTypeChangedEvent.TYPE }.action.accept(
                EcosEventsListener.RecordTypeChanged(
                    version = null,
                    record = docRef,
                    recordDispML = MLText("Doc"),
                    time = now,
                    user = "user1",
                    typeNameBefore = MLText("A"),
                    typeNameAfter = MLText("B")
                )
            )
            subscriptions.single { it.eventType == RecordChangedEvent.TYPE }.action.accept(
                EcosEventsListener.RecordUpdated(
                    version = null,
                    record = docRef,
                    recordTypeId = "doc",
                    recordDispML = MLText("Doc"),
                    time = now,
                    user = "user1",
                    changed = emptyList(),
                    assocs = emptyList(),
                    typeAtts = emptyList()
                )
            )
            subscriptions.single { it.eventType == EcosCommentHistoryEventListener.COMMENT_DELETE_EVENT }.action.accept(
                EcosCommentHistoryEventListener.CommentEvent(
                    record = docRef,
                    time = now,
                    user = "user1",
                    commentRecord = EntityRef.valueOf("emodel/comment@1"),
                    text = "deleted comment"
                )
            )
            subscriptions.single { it.eventType == BPMN_EVENT_USER_TASK_CREATE }.action.accept(
                UserTaskEvent(
                    taskId = EntityRef.valueOf("eproc/wftask@1"),
                    procInstanceId = EntityRef.valueOf("eproc/bpmn-proc@1"),
                    name = MLText("Task"),
                    document = docRef,
                    time = now,
                    user = "user1"
                )
            )
            subscriptions.single { it.eventType == PROC_DEF_EVENT_CREATE }.action.accept(
                ProcDefEvent(
                    procDefRef = EntityRef.valueOf("eproc/bpmn-def@1"),
                    version = 1.0,
                    time = now,
                    user = "user1"
                )
            )
        }

        // When disabled, none of the listeners should persist history records
        fireSampleEvents()
        assertThat(recordedEventTypes).isEmpty()

        // When re-enabled, listeners record normally
        config.enabled = true
        fireSampleEvents()
        assertThat(recordedEventTypes).containsExactlyInAnyOrder(
            "node.created",
            "status.changed",
            "type.changed",
            "comment.deleted",
            "task.created",
            "node.created"
        )
    }
}
