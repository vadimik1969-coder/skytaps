package io.github.himanshujain112.skytaps.ui

import android.content.pm.ApplicationInfo
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.himanshujain112.skytaps.GeminiVision
import io.github.himanshujain112.skytaps.GeminiVoice
import io.github.himanshujain112.skytaps.Mode
import io.github.himanshujain112.skytaps.OpenAiVoice
import io.github.himanshujain112.skytaps.Provider
import io.github.himanshujain112.skytaps.R
import io.github.himanshujain112.skytaps.shareVoiceTrace

@Composable
fun SettingsScreen(access: Access, connection: Connection, back: () -> Unit) {
    BackHandler(onBack = back)
    val context = LocalContext.current
    val version = remember { context.installedVersion() }
    val diagnosticBuild = remember { context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 }
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 72.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back) { Glyph(R.drawable.ic_back, Ink, label = "Back") }
            Text("Настройки", Modifier.weight(1f), fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Ink)
            Text("v$version", fontSize = 13.sp, color = Subtle)
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            ModeSettings(connection)
            AssistantSettings()
            if (diagnosticBuild) Panel {
                Text("Диагностика SkyTaps", fontWeight = FontWeight.SemiBold)
                Body("Полный журнал может содержать распознанные команды и технические сведения об интерфейсе. Перед отправкой проверьте файл; снимки экрана в журнал не добавляются. Для обезличенного отчёта используйте экспорт диагностики.")
                Primary("Отправить журнал диагностики", enabled = true, icon = null) {
                    runCatching { context.shareVoiceTrace() }
                }
            }
            Text("Разрешения", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Permissions(access)
            GrafanaDiagnosticsSettings()
            Panel { UpdatePreference() }
            connection.disconnectPreviousLogin?.let { disconnect ->
                TextButton(onClick = disconnect, enabled = !connection.busy) {
                    Text("Отключить предыдущий вход ChatGPT")
                }
            }
            OpenSourceLicenses()
        }
    }
}

@Composable
fun ModeSettings(connection: Connection) {
    Panel {
        ModeSelector(connection)
        HorizontalDivider(color = Edge)
        Spacer(Modifier.height(12.dp))
        if (connection.mode == Mode.SKYDIVE) SkydiveSettings(connection)
        else when (connection.provider) {
            Provider.LOCAL -> Body("Распознавание речи выполняется на этом телефоне. Попробуйте команды «Открой часы» или «На главный экран».")
            Provider.OPENAI, Provider.GEMINI -> ApiSettings(connection)
            Provider.COMPAT -> CompatSettings(connection)
        }
        if (connection.busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
            TextButton(onClick = connection.cancel) { Text("Cancel") }
        }
        connection.message?.let { Text(it, color = Bad, modifier = Modifier.padding(vertical = 8.dp)) }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun ApiSettings(connection: Connection) {
    val openAI = connection.provider == Provider.OPENAI
    val company = if (openAI) "OpenAI" else "Google"
    Body("$company получает аудио в реальном времени и видимые подписи на экране. Возможна оплата по тарифам API.")
    if (connection.mode.gemini == GeminiVoice.DUPLEX)
        Body("Режим Duplex продолжает слушать во время ответа. Оплата может взиматься за всё время соединения, включая паузы, и за обработку запросов.")
    if (connection.mode.openAi == OpenAiVoice.LIVE)
        Body("Для действий на телефоне используется отдельная модель Responses. Оплата может взиматься за обе модели.")
    ApiKey(connection)
    if (!openAI) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text("Озвучивать ответы", Modifier.weight(1f), fontWeight = FontWeight.Medium)
            Switch(connection.speak, onCheckedChange = connection.setSpeak)
        }
        Text("По умолчанию включено для работы без рук. Отключение звука не уменьшает стоимость обработки аудио.",
            color = Subtle, fontSize = 13.sp)
    }
    if (!openAI || connection.mode.openAi == OpenAiVoice.REALTIME) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text("Передавать снимки экрана", Modifier.weight(1f), fontWeight = FontWeight.Medium)
            Switch(connection.images, onCheckedChange = connection.shareImages)
        }
        Text("Только во время активных сеансов. На снимках может быть личная информация.",
            color = Subtle, fontSize = 13.sp)
        if (!openAI && connection.images) {
            Text("Визуальное управление", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp))
            GeminiVision.entries.forEach { choice ->
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).selectable(
                    selected = connection.vision == choice, enabled = !connection.busy,
                    onClick = { connection.setVision(choice) }
                ), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = connection.vision == choice, onClick = null)
                    Spacer(Modifier.width(10.dp))
                    Text(choice.title, color = Ink, fontSize = 15.sp)
                }
            }
            Text("Для сложных задач снимки экрана и команды передаются отдельной модели Gemini. Возможна дополнительная плата за API.",
                color = Subtle, fontSize = 13.sp)
        }
    }
}

@Composable
internal fun ChatGptSignIn(signIn: () -> Unit) {
    Button(onClick = signIn, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 3.dp),
        shape = RoundedCornerShape(18.dp), colors = ButtonDefaults.buttonColors(containerColor = Color.Black)) {
        Glyph(R.drawable.ic_openai, Color.White, 48)
        Text(stringResource(R.string.skydive_sign_in), color = Color.White, fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(end = 12.dp))
    }
}

@Composable
internal fun ApiKey(connection: Connection) {
    if (connection.configured) {
        TextButton(onClick = { connection.key(connection.provider, "") }, enabled = !connection.busy) { Text("Удалить ключ API") }
    } else {
        val handler = LocalUriHandler.current
        val key = remember(connection.provider) { TextFieldState() }
        TextButton(onClick = {
            handler.openUri(if (connection.provider == Provider.OPENAI) "https://platform.openai.com/api-keys" else "https://aistudio.google.com/apikey")
        }) { Text("Получить ключ API") }
        OutlinedSecureTextField(key, enabled = !connection.busy,
            label = { Text("Ваш ключ API") }, modifier = Modifier.fillMaxWidth(),
            textObfuscationMode = TextObfuscationMode.Hidden, shape = RoundedCornerShape(14.dp))
        Text("Зашифровано на этом устройстве", color = Subtle, fontSize = 13.sp, modifier = Modifier.padding(vertical = 9.dp))
        if (!connection.busy) Primary("Подключить ${connection.provider.title}", enabled = key.text.isNotBlank(), icon = null) {
            connection.key(connection.provider, key.text.toString())
        }
    }
}
