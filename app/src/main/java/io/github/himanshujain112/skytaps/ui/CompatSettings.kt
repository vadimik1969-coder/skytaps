package io.github.himanshujain112.skytaps.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.himanshujain112.skytaps.Skytaps
import io.github.himanshujain112.skytaps.compat.CompatClient
import io.github.himanshujain112.skytaps.chat.UserNotice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Settings for the Custom (OpenAI-compatible) provider: base URL, API key and model ID, all entered by the
 * user. Nothing is preselected. Models can optionally be listed from the endpoint's /models.
 */
@Composable
fun CompatSettings(connection: Connection? = null) {
    val app = LocalContext.current.applicationContext as Skytaps
    val client = app.compat
    val savedBase by client.base.collectAsStateWithLifecycle()
    val savedModel by client.model.collectAsStateWithLifecycle()
    val ready by client.configured.collectAsStateWithLifecycle()
    val noThinking by client.disableThinking.collectAsStateWithLifecycle()
    var base by rememberSaveable(savedBase) { mutableStateOf(savedBase) }
    var model by rememberSaveable(savedModel) { mutableStateOf(savedModel) }
    val key = remember { TextFieldState() }
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var models by remember { mutableStateOf<List<String>>(emptyList()) }
    val scope = rememberCoroutineScope()
    fun run(block: suspend () -> String) {
        if (busy) return
        busy = true
        status = null
        scope.launch {
            status = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: UserNotice) {
                e.message
            } catch (e: CompatClient.HttpFailure) {
                e.userMessage()
            } catch (_: Exception) {
                "Couldn’t complete that. Check the values and try again."
            } finally {
                busy = false
            }
        }
    }

    Body("Используйте любой API, совместимый с OpenAI. Запросы, подписи элементов экрана и снимки отправляются на указанный вами адрес. Возможна оплата API.")
    OutlinedTextField(base, { base = it.take(300) }, Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true,
        label = { Text("Base URL (https://…/v1)") }, shape = RoundedCornerShape(14.dp), enabled = !busy)
    OutlinedSecureTextField(key, enabled = !busy, modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        label = { Text(if (client.keySaved) "API key (saved, enter to replace)" else "Your API key") },
        textObfuscationMode = TextObfuscationMode.Hidden, shape = RoundedCornerShape(14.dp))
    OutlinedTextField(model, { model = it.take(160) }, Modifier.fillMaxWidth().padding(top = 6.dp), singleLine = true,
        label = { Text("Идентификатор модели") }, shape = RoundedCornerShape(14.dp), enabled = !busy)
    Text("Зашифровано на этом устройстве", color = Subtle, fontSize = 13.sp, modifier = Modifier.padding(vertical = 6.dp))
    Row(Modifier.fillMaxWidth()) {
        TextButton(enabled = !busy && base.isNotBlank(), onClick = {
            run {
                models = app.compat.models(base, key.text.toString())
                if (models.isEmpty()) "Список моделей не получен. Введите идентификатор модели вручную." else "Найдено моделей: ${models.size}."
            }
        }) { Text("Найти модели") }
        TextButton(enabled = !busy && base.isNotBlank() && model.isNotBlank(), onClick = {
            run { app.compat.test(base, key.text.toString(), model) }
        }) { Text("Проверить соединение") }
    }
    if (models.isNotEmpty()) {
        val query = model.trim().lowercase()
        val shown = models.filter { query.isEmpty() || query in it.lowercase() }.take(30)
        Panel {
            shown.forEach { id ->
                Text(id, color = Ink, fontSize = 14.sp, modifier = Modifier.fillMaxWidth()
                    .clickable { model = id; models = emptyList() }.padding(vertical = 10.dp))
            }
        }
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 6.dp))
    status?.let { Text(it, color = if (it.startsWith("Connected") || it.endsWith("found.") || it == "Saved.") Subtle else Bad,
        modifier = Modifier.padding(vertical = 4.dp)) }
    val changed = base != savedBase || model != savedModel || key.text.isNotEmpty()
    if (changed || !ready) Primary("Сохранить", enabled = !busy && base.isNotBlank() && model.isNotBlank() &&
        (client.keySaved || key.text.isNotBlank()), icon = null) {
        run {
            app.compat.save(base, key.text.toString(), model)
            key.edit { replace(0, length, "") }
            "Saved."
        }
    }
    if (client.keySaved) TextButton(onClick = { run { app.compat.forget(); "Ключ API удалён." } }, enabled = !busy) {
        Text("Удалить ключ API")
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text("Ускорить ответы моделей с рассуждением", Modifier.weight(1f), fontWeight = FontWeight.Medium)
        Switch(noThinking, onCheckedChange = client::setDisableThinking)
    }
    Text("Необязательно. Просит модель пропустить этап рассуждения (chat_template_kwargs). Автоматически отключается, если API не поддерживает эту настройку.",
        color = Subtle, fontSize = 13.sp)
    if (connection != null) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text("Передавать снимки экрана", Modifier.weight(1f), fontWeight = FontWeight.Medium)
            Switch(connection.images, onCheckedChange = connection.shareImages)
        }
        Text("Позволяет модели видеть экран. Нужна модель с поддержкой изображений. На снимках может быть личная информация.",
            color = Subtle, fontSize = 13.sp)
    }
}
