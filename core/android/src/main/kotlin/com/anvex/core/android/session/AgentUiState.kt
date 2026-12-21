package com.anvex.core.android.session

import com.anvex.core.ai.AiError
import com.anvex.core.engine.QuickAction
import com.anvex.core.model.ActionStatus
import com.anvex.core.model.ArtifactSummary

data class AgentActionUi(
    val actionId: String,
    val type: String,
    val filePath: String? = null,
    val command: String? = null,
    val status: ActionStatus = ActionStatus.PENDING,
    val note: String? = null,
    val streamingBytes: Int = 0,
    val outputName: String? = null,
)

data class AgentArtifactUi(
    val id: String,
    val title: String,
    val actions: List<AgentActionUi> = emptyList(),
)

data class AgentUiState(
    val streaming: Boolean = false,
    val streamText: String = "",
    val artifacts: List<AgentArtifactUi> = emptyList(),
    val quickActions: List<QuickAction> = emptyList(),
    val error: AiError? = null,
    val engineError: String? = null,
    val filesRevision: Int = 0,
    val completedArtifact: ArtifactSummary? = null,
    val statusLine: String? = null,
    val streamReasoning: String = "",
    val memoryNote: String? = null,
    val contextWarning: String? = null,
) {
    val currentArtifact: AgentArtifactUi? get() = artifacts.lastOrNull()
}
