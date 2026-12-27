package io.github.himanshujain112.skytaps.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.himanshujain112.skytaps.Skytaps
import io.github.himanshujain112.skytaps.diagnostics.GrafanaConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun GrafanaDiagnosticsSettings() {
    val context = LocalContext.current
    val app = context.applicationContext as Skytaps
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(GrafanaConfig.enabled(context)) }
    var configured by remember { mutableStateOf(GrafanaConfig.hasToken(context)) }
    var editing by remember { mutableStateOf(!configured) }
    var token by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("Облачная отправка выключена до вашего включения.") }
    var busy by remember { mutableStateOf(false) }

    Panel {
        Text("Grafana Cloud — диагностика", fontSize = 18.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
        Body("При включённой отправке в Grafana передаются финальные распознанные команды, текстовые ответы Gemini, аргументы и результаты телефонных инструментов (включая текстовые наблюдения экрана), а также технические события и задержки. Перед отправкой текст очищается от известных паролей, токенов, кодов подтверждения, адресов почты и длинных числовых последовательностей. Аудиозаписи, фотографии и видеокадры не передаются. Не диктуйте пароли и платёжные данные.")
        Body("OTLP: ${GrafanaConfig.OTLP_ENDPOINT}\nInstance ID: ${GrafanaConfig.INSTANCE_ID}")
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Отправлять диагностику автоматически", Modifier.weight(1f))
            Switch(
                checked = enabled,
                enabled = configured && !busy,
                onCheckedChange = {
                    enabled = it
                    GrafanaConfig.setEnabled(context, it)
                    if (it) app.grafanaDiagnostics.onEvent()
                    status = if (it) "Автоматическая отправка включена." else "Автоматическая отправка остановлена."
                }
            )
        }
        if (editing || !configured) {
            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Токен политики доступа Grafana Cloud") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                enabled = !busy
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                enabled = !busy && (token.isNotBlank() || configured),
                onClick = {
                    if (token.isNotBlank()) {
                        runCatching { GrafanaConfig.saveToken(context, token) }
                            .onSuccess {
                                token = ""
                                configured = true
                                editing = false
                                enabled = true
                                status = "Токен сохранён в Android Keystore. Проверяю OTLP…"
                            }
                            .onFailure { status = "Не удалось безопасно сохранить токен." }
                    }
                    if (configured || token.isBlank()) {
                        busy = true
                        scope.launch {
                            val result = runCatching {
                                withContext(Dispatchers.IO) { app.grafanaDiagnostics.testConnection() }
                            }
                            busy = false
                            status = result.fold(
                                { app.grafanaDiagnostics.onEvent(); "Связь подтверждена: logs HTTP ${it.logsStatus}, traces HTTP ${it.tracesStatus}." },
                                { "Проверка не прошла: ${it.message ?: "ошибка соединения"}" }
                            )
                        }
                    }
                }
            ) { Text(if (busy) "Проверка…" else "Сохранить и проверить") }
            if (configured && !editing) {
                Button(enabled = !busy, onClick = { editing = true }) { Text("Заменить токен") }
            }
        }
        if (configured) {
            TextButtonCompat(
                enabled = !busy,
                onClick = {
                    GrafanaConfig.clear(context)
                    configured = false
                    enabled = false
                    editing = true
                    token = ""
                    status = "Токен удалён с устройства. Отправка выключена."
                },
                text = "Удалить токен"
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(status, color = Subtle, fontSize = 13.sp)
    }
}

@Composable
private fun TextButtonCompat(enabled: Boolean, onClick: () -> Unit, text: String) {
    androidx.compose.material3.TextButton(onClick = onClick, enabled = enabled) { Text(text) }
}
