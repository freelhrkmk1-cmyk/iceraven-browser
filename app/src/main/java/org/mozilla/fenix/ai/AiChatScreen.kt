/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import mozilla.components.compose.base.InfoCard
import mozilla.components.compose.base.InfoType
import mozilla.components.compose.base.button.OutlinedButton
import mozilla.components.compose.base.theme.PreviewThemeProvider
import mozilla.components.compose.base.theme.Theme
import mozilla.components.ui.icons.R as iconsR
import org.mozilla.fenix.R
import org.mozilla.fenix.theme.FirefoxTheme

/** One row in the chat history: a message plus, for assistant replies, which provider answered. */
private data class ChatRow(
    val message: AiMessage,
    val provider: AiProvider? = null,
)

/**
 * The YX AI assistant chat UI shown inside [AiDialogFragment].
 *
 * Owns only in-memory chat state (the message list lives for as long as the panel is open).
 * Network calls go through [chatClient] with the user's own keys from [apiKeys]; nothing is sent
 * anywhere until the user types a message and taps send.
 *
 * @param apiKeys The user's stored API keys.
 * @param chatClient The direct API client (Muse primary, Gemini fallback).
 * @param onOpenSettings Invoked when the user taps the settings button or the no-keys action.
 */
@Composable
fun AiChatScreen(
    apiKeys: AiApiKeys,
    chatClient: AiChatClient,
    onOpenSettings: () -> Unit,
) {
    val messages = remember { mutableStateListOf<ChatRow>() }
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    var isSending by remember { mutableStateOf(false) }
    var errorResId by remember { mutableStateOf<Int?>(null) }
    val listState = rememberLazyListState()

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.size - 1)
        }
    }

    fun send() {
        val prompt = input.trim()
        if (prompt.isEmpty() || isSending) return
        input = ""
        errorResId = null
        messages.add(ChatRow(AiMessage(AiRole.User, prompt)))
        isSending = true
        scope.launch {
            when (val result = chatClient.chat(messages.map { it.message })) {
                is AiChatResult.Success -> {
                    messages.add(ChatRow(AiMessage(AiRole.Assistant, result.text), result.provider))
                }
                is AiChatResult.Failure -> {
                    errorResId = if (result.noKeysConfigured) {
                        R.string.ai_chat_error_no_keys
                    } else {
                        R.string.ai_chat_error_generic
                    }
                }
            }
            isSending = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        AiChatHeader(onOpenSettings = onOpenSettings)

        if (!apiKeys.hasAnyKey) {
            Spacer(modifier = Modifier.height(8.dp))
            InfoCard(
                description = stringResource(id = R.string.ai_chat_error_no_keys),
                type = InfoType.Info,
                verticalRowAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                text = stringResource(id = R.string.ai_chat_error_no_keys_action),
                modifier = Modifier.fillMaxWidth(),
                onClick = onOpenSettings,
            )
        }

        if (messages.isEmpty() && apiKeys.hasAnyKey) {
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = stringResource(id = R.string.ai_chat_empty_state),
                style = FirefoxTheme.typography.body2,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(messages) { row ->
                AiMessageBubble(row = row)
            }
            if (isSending) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(id = R.string.ai_chat_thinking),
                            style = FirefoxTheme.typography.body2,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        errorResId?.let { resId ->
            InfoCard(
                description = stringResource(id = resId),
                type = InfoType.Error,
                verticalRowAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(8.dp))
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = { Text(text = stringResource(id = R.string.ai_chat_input_hint)) },
                modifier = Modifier.weight(1f),
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
                shape = RoundedCornerShape(24.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            IconButton(
                onClick = { send() },
                enabled = input.isNotBlank() && !isSending,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Send,
                    contentDescription = stringResource(id = R.string.ai_chat_send),
                )
            }
        }
    }
}

@Composable
private fun AiChatHeader(onOpenSettings: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(id = R.string.ai_assistant_title),
            modifier = Modifier
                .weight(1f)
                .semantics { heading() },
            style = FirefoxTheme.typography.headline7,
        )
        IconButton(onClick = onOpenSettings) {
            Icon(
                painter = painterResource(id = iconsR.drawable.mozac_ic_settings_24),
                contentDescription = stringResource(id = R.string.ai_chat_open_settings),
            )
        }
    }
}

@Composable
private fun AiMessageBubble(row: ChatRow) {
    val isUser = row.message.role == AiRole.User
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = if (isUser) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
            modifier = Modifier.fillMaxWidth(0.85f),
        ) {
            Text(
                text = row.message.text,
                style = FirefoxTheme.typography.body2,
                modifier = Modifier.padding(12.dp),
            )
        }
        if (!isUser) {
            row.provider?.let { provider ->
                Text(
                    text = stringResource(
                        id = when (provider) {
                            AiProvider.CLAUDE -> R.string.ai_chat_provider_claude
                            AiProvider.GEMINI -> R.string.ai_chat_provider_gemini
                        },
                    ),
                    style = FirefoxTheme.typography.caption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp),
                )
            }
        }
    }
}

@Preview
@Composable
private fun AiChatScreenPreview(@PreviewParameter(PreviewThemeProvider::class) theme: Theme) {
    FirefoxTheme(theme) {
        Surface {
            // Preview only: static content, no client or keys.
            val messages = remember {
                mutableStateListOf(
                    ChatRow(AiMessage(AiRole.User, "What is Firefox?")),
                    ChatRow(
                        AiMessage(AiRole.Assistant, "Firefox is a web browser."),
                        AiProvider.CLAUDE,
                    ),
                )
            }
            AiChatPreviewContent(messages = messages)
        }
    }
}

@Composable
private fun AiChatPreviewContent(messages: SnapshotStateList<ChatRow>) {
    Column(modifier = Modifier.padding(16.dp)) {
        AiChatHeader(onOpenSettings = {})
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(messages) { row ->
                AiMessageBubble(row = row)
            }
        }
    }
}
