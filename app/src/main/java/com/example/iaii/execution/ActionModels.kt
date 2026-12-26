package com.example.iaii.execution

enum class AssistantState(val labelPt: String) {
    OFF("Desativado"),
    CHECKING("A observar"),
    READY("Pronto"),
    LISTENING("A ouvir"),
    UNDERSTANDING("A compreender"),
    RESPONDING("A responder"),
    PLANNING("A planear"),
    EXECUTING("A executar"),
    AWAITING_CHOICE("A aguardar escolha"),
    AWAITING_AUTHORIZATION("A aguardar confirmação"),
    VERIFYING("A verificar"),
    RECOVERING("A recuperar"),
    PAUSED("Pausado"),
    CANCELLED("Cancelado"),
    COMPLETED("Concluído"),
    ERROR("Falhou")
}

enum class ActionType(val wireName: String) {
    OPEN_APP("open_app"),
    FIND_AND_CLICK("find_and_click"),
    TYPE_TEXT("type_text"),
    SWIPE("swipe"),
    SCROLL("scroll"),
    LONG_CLICK("long_click"),
    BACK("back"),
    HOME("home"),
    READ_SCREEN("read_screen"),
    WAIT("wait"),
    VERIFY_ELEMENT("verify_element"),
    PLAYSTORE_INSTALL("playstore_install"),
    SEARCH_IN_APP("search_in_app"),
    LIKE_VISIBLE_POSTS("like_visible_posts"),
    CONTINUOUS_VIDEO_NEXT("continuous_video_next"),
    STOP_LOOP("stop_loop"),
    CONVERSE_WITH_APP("converse_with_app"),
    SETTINGS_UNINSTALL_APP("settings_uninstall_app"),
    PLAY_MUSIC_LOCAL("play_music_local"),
    MEDIA_CONTROL("media_control"),
    VOLUME_CONTROL("volume_control"),
    REPEAT_LAST_ACTION("repeat_last_action"),
    GO_BACK_CONTEXT("go_back_context"),
    SYSTEM_SETTING_TOGGLE("system_setting_toggle"),
    SEARCH_LOCAL_FILES("search_local_files");

    companion object {
        fun fromWireName(value: String): ActionType? {
            val clean = value.trim().lowercase()
            return entries.firstOrNull { it.wireName == clean }
        }
    }
}

data class PlannedAction(
    val action: ActionType,
    val target: String = "",
    val text: String = "",
    val direction: String = "",
    val timeoutMs: Long = 0L
)

data class ActionPlan(
    val reply: String,
    val needsClarification: Boolean,
    val clarificationQuestion: String,
    val actions: List<PlannedAction>,
    val goalCompleted: Boolean = true,
    val engineName: String = "",
    val modelUsed: String = "",
    val isPlaceholder: Boolean = false,
    val notice: String? = null
)

data class PendingConfirmation(
    val commandText: String,
    val action: PlannedAction,
    val riskLabel: String,
    val reason: String
)

data class ChoiceOption(
    val index: Int,
    val label: String,
    val boundsLeft: Int,
    val boundsTop: Int,
    val boundsRight: Int,
    val boundsBottom: Int
)

data class PendingChoice(
    val contextLabel: String,
    val appName: String,
    val query: String,
    val options: List<ChoiceOption>,
    val installAfterOpen: Boolean = false,
    val actionKind: String = ACTION_PLAYSTORE_INSTALL
) {
    companion object {
        const val ACTION_PLAYSTORE_INSTALL = "playstore_install"
        const val ACTION_OPEN_SEARCH_RESULT = "open_search_result"
    }
}

data class QueuedCommand(
    val id: Long,
    val text: String,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class ChatTurn(
    val role: String,
    val text: String
)
