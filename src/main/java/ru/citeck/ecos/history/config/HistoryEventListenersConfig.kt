package ru.citeck.ecos.history.config

import org.springframework.stereotype.Component
import ru.citeck.ecos.config.lib.consumer.bean.EcosConfig

@Component
class HistoryEventListenersConfig {

    companion object {
        const val CONFIG_ID = "history-event-listeners-enabled"
    }

    @EcosConfig(CONFIG_ID)
    @Volatile
    var enabled: Boolean = true
}
