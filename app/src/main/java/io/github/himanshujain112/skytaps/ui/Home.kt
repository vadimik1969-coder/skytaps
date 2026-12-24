package io.github.himanshujain112.skytaps.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.himanshujain112.skytaps.GeminiVoice
import io.github.himanshujain112.skytaps.Mode
import io.github.himanshujain112.skytaps.OpenAiVoice
import io.github.himanshujain112.skytaps.Provider
import io.github.himanshujain112.skytaps.R
import io.github.himanshujain112.skytaps.skydive.SkydiveState

@Composable
internal fun Home(
    connection: Connection,
    phase: SkydiveState.Phase,
    wakeActive: Boolean,
    wakeModelReady: Boolean,
    settings: () -> Unit,
    start: () -> Unit,
    command: (Boolean) -> Unit,
    showControls: () -> Unit,
    wake: () -> Unit,
    github: (String) -> Unit
) {
    val skydive = connection.mode == Mode.SKYDIVE
    val live = skydive && phase is SkydiveState.Phase.Live
    val connecting = skydive && phase is SkydiveState.Phase.Connecting
    val ended = if (skydive) phase as? SkydiveState.Phase.Ended else null
    val active = live || connecting
    val enabled = !connection.busy && !connection.checking
    var help by rememberSaveable { mutableStateOf(false) }
    val mascot = @Composable {
        NimbusButton(enabled, skydive, live, connecting, start, command, showControls)
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val horizontal = maxWidth > maxHeight && maxHeight < 440.dp
        val largeText = LocalDensity.current.fontScale > 1.4f
        val compact = maxHeight < 560.dp || largeText
        val tight = maxHeight < 315.dp || (maxHeight < 560.dp && largeText)
        val inset = if (maxWidth < 350.dp || horizontal) 16.dp else 24.dp
        val greeting = @Composable { Greeting(live, connecting, ended, compact, tight) }
        val actions = @Composable { StartActions(connection, enabled, active, tight, wakeActive, wakeModelReady, start, wake) }
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().padding(horizontal = inset).height(if (compact) 56.dp else 72.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Brand() }
                IconButton(onClick = { help = true }) {
                    Glyph(R.drawable.ic_help, Ink, 23, "Как это работает")
                }
                IconButton(onClick = settings, modifier = Modifier.background(Color.White, CircleShape)) {
                    Glyph(R.drawable.ic_tune, Ink, 22, "Настройки")
                }
            }

            if (horizontal) {
                Row(Modifier.fillMaxWidth().weight(1f).padding(horizontal = inset),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(if (largeText) .35f else .43f), contentAlignment = Alignment.Center) { mascot() }
                    Column(Modifier.weight(if (largeText) .65f else .57f), horizontalAlignment = Alignment.CenterHorizontally) {
                        if (this@BoxWithConstraints.maxHeight >= 290.dp || ended != null) {
                            greeting()
                            Spacer(Modifier.height(8.dp))
                        }
                        actions()
                    }
                }
            } else {
                Spacer(Modifier.weight(if (compact) .08f else .16f))
                greeting()
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) { mascot() }
                Box(Modifier.padding(horizontal = inset).widthIn(max = 344.dp)) { actions() }
                Spacer(Modifier.weight(if (compact) .08f else .17f))
            }
            Box(Modifier.padding(bottom = if (compact) 0.dp else 8.dp)) { GitHubLinks(github) }
        }
    }
    if (help) HowItWorks(skydive) { help = false }
}

@Composable
private fun Greeting(live: Boolean, connecting: Boolean, error: SkydiveState.Phase.Ended?, compact: Boolean, tight: Boolean) {
    Column(Modifier.padding(horizontal = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (!tight) {
            Text(when {
                live -> "Skydive запущен"
                connecting -> "Подключение…"
                else -> "Чем могу помочь?"
            }, color = Ink, fontWeight = FontWeight.Bold, letterSpacing = (-1.2).sp,
                autoSize = TextAutoSize.StepBased(minFontSize = 16.sp, maxFontSize = if (compact) 27.sp else 35.sp),
                maxLines = 1, textAlign = TextAlign.Center)
            Spacer(Modifier.height(if (compact) 4.dp else 8.dp))
        }
        if (error != null) SkydiveStatus(error)
        else Text(buildAnnotatedString {
            if (live || connecting) append(if (tight) "Skydive" else "Нажмите на Нимб, чтобы вернуться к сеансу.")
            else {
                append(if (tight) "Say " else  "Нажмите на Нимб и скажите ")
                withStyle(SpanStyle(color = Purple, fontWeight = FontWeight.SemiBold)) {
                    append("“Open\u00A0Clock”")
                }
            }
        }, color = Subtle, fontSize = if (compact) 14.sp else 16.sp,
            lineHeight = if (compact) 18.sp else 22.sp, textAlign = TextAlign.Center)
    }
}

@Composable
private fun StartActions(connection: Connection, enabled: Boolean, active: Boolean, tight: Boolean, wakeActive: Boolean, wakeModelReady: Boolean, start: () -> Unit, wake: () -> Unit) {
    val shape = RoundedCornerShape(21.dp)
    val label = when {
        active -> if (tight) "Вернуться" else "Вернуться к сеансу"
        tight -> "Начать"
        else -> "Начать управление"
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Button(onClick = start, enabled = enabled, shape = shape,
            colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent),
            contentPadding = PaddingValues(0.dp),
            modifier = Modifier.fillMaxWidth().shadow(if (enabled) 10.dp else 0.dp, shape,
                ambientColor = Purple, spotColor = Purple)) {
            Row(Modifier.fillMaxWidth()
                .background(Brush.horizontalGradient(listOf(Color(0xFF6957EF), Color(0xFF4F3ADC))),
                    alpha = if (enabled) 1f else .45f)
                .heightIn(min = 60.dp).padding(horizontal = 8.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Glyph(if (active) R.drawable.ic_arrow else R.drawable.ic_mic, Color.White, 22)
                Spacer(Modifier.width(10.dp))
                Text(label,
                    color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center)
            }
        }
        Spacer(Modifier.height(12.dp))
        if (connection.mode != Mode.SKYDIVE) {
            TextButton(onClick = wake, enabled = enabled && connection.mode.provider == Provider.GEMINI, modifier = Modifier.fillMaxWidth()) {
                Text(when {
                    wakeActive -> "Отключить ожидание «Привет, Бабл»"
                    !wakeModelReady -> "Загрузить модель для «Привет, Бабл»"
                    else -> "Включить фразу «Привет, Бабл»"
                }, color = if (enabled && connection.provider == Provider.GEMINI) Purple else Subtle, textAlign = TextAlign.Center)
            }
        }
        Surface(shape = RoundedCornerShape(24.dp), color = Color.White.copy(alpha = .85f)) {
            ModeSelector(connection, home = true)
        }
    }
}

@Composable
private fun NimbusButton(
    enabled: Boolean, skydive: Boolean, live: Boolean, connecting: Boolean,
    start: () -> Unit, command: (Boolean) -> Unit, showControls: () -> Unit
) {
    var shortcuts by remember { mutableStateOf(false) }
    Box(Modifier.sizeIn(maxWidth = 396.dp, maxHeight = 396.dp).aspectRatio(1f).nimbusBackdrop(),
        contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxSize(.62f).clip(CircleShape)
            .semantics { contentDescription = "Nimbus" }
            .combinedClickable(enabled = enabled, role = Role.Button,
                onClickLabel = if (live || connecting) "Вернуться в Skydive" else "Запустить Нимб",
                onLongClickLabel = "Быстрые команды Нимба", onLongClick = { shortcuts = true },
                onClick = start)) {
            AndroidView(factory = { NimbusView(it) }, modifier = Modifier.fillMaxSize())
            DropdownMenu(expanded = shortcuts, onDismissRequest = { shortcuts = false }) {
                if (!skydive) DropdownMenuItem(
                    text = { Text("Сказать команду") }, leadingIcon = { Glyph(R.drawable.ic_mic, size = 20) },
                    onClick = { shortcuts = false; command(true) })
                DropdownMenuItem(
                    text = { Text(if (skydive && !live) "Ввести текст" else "Ввести команду") },
                    leadingIcon = { Glyph(R.drawable.ic_keyboard, size = 20) }, enabled = !connecting,
                    onClick = { shortcuts = false; command(false) })
                DropdownMenuItem(
                    text = { Text(if (live || connecting) "Остановить Skydive" else "Показать Нимб") },
                    leadingIcon = { Glyph(if (live || connecting) R.drawable.ic_stop else R.drawable.ic_cursor, size = 20) },
                    onClick = { shortcuts = false; showControls() })
            }
        }
    }
}

@Composable
private fun HowItWorks(skydive: Boolean, dismiss: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, containerColor = Color.White, titleContentColor = Ink,
        title = { Text("Как это работает", fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Hint(R.drawable.ic_mic, "Выберите режим, нажмите на Нимб и скажите «Открой часы».")
                Hint(R.drawable.ic_keyboard, "Удерживайте Нимб на главном экране, чтобы ввести команду или открыть быстрые команды.")
                Hint(R.drawable.ic_stop, if (skydive) "Нажмите «Остановить» на панели Skydive, чтобы завершить передачу."
                    else "Нажмите на плавающий значок, чтобы приостановить или остановить работу.")
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("Понятно") } })
}

@Composable
fun LiveConsent(
    connection: Connection, downloaded: Boolean, russianLocal: Boolean, progress: Int?, error: String?,
    download: () -> Unit, close: () -> Unit, begin: () -> Unit
) {
    val provider = connection.provider
    val stream = connection.mode.streamsAudio
    val needsModel = !downloaded && !stream
    AlertDialog(
        onDismissRequest = close,
        icon = { AndroidView(factory = { NimbusView(it) }, modifier = Modifier.size(76.dp)) },
        title = { Text("Голосовое управление", fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(when (provider) {
                    Provider.LOCAL -> if (russianLocal)
                        "Нимб распознаёт русскую речь и выполняет подходящие команды на этом телефоне. Аудио не покидает устройство."
                        else "Нимб распознаёт английскую речь и выполняет подходящие команды на этом телефоне. Аудио не покидает устройство."
                    Provider.OPENAI -> "${connection.mode.title}: звук с микрофона передаётся OpenAI, ответы озвучиваются. Для управления телефоном используются подписи элементов экрана. Возможна оплата API."
                    Provider.COMPAT -> "Нимб распознаёт вашу речь средствами телефона и озвучивает ответы. Запросы, подписи элементов экрана и снимки отправляются выбранному вами сервису. Возможна оплата API."
                    Provider.GEMINI -> "${connection.mode.title}: звук с микрофона и подписи элементов экрана передаются Google. Нимб отвечает на языке, на котором вы говорите. Gemini может сохранять контекст сеанса для повторного подключения. Возможна оплата API."
                })
                if (connection.mode.openAi == OpenAiVoice.LIVE)
                    Text("Для действий на телефоне используется отдельная модель Responses. Оплата может взиматься за обе модели.")
                if (connection.images) Text("Также будут передаваться изображения экрана. На них может быть личная информация. Это можно отключить в настройках.")
                if (connection.mode == Mode.GEMINI_LIVE)
                    Text("Прямая голосовая команда может отправить сообщение в распознанный чат. Скажите «введи текст», чтобы подготовить сообщение без отправки.")
                if (provider == Provider.GEMINI && connection.mode.gemini == GeminiVoice.DUPLEX)
                    Text("Режим Duplex слушает, пока отвечает. Может тарифицироваться всё время соединения, включая паузы и обработку запросов. Нажмите на Нимб, чтобы завершить сеанс.")
                if (provider == Provider.GEMINI && connection.images && connection.vision.model != null)
                    Text("${connection.vision.title} также получает подходящие снимки экрана и команды для планирования действий. Возможна дополнительная оплата.")
                Text("Голоса поблизости могут запускать задачи. Обычные действия выполняются автоматически. Перед оплатой, отправкой сообщений и изменением учётных записей Нимб запрашивает голосовое подтверждение. Скажите «останови прослушивание», чтобы завершить сеанс.")
                if (needsModel && progress == null) Text(if (russianLocal)
                    "Для локального распознавания русского языка необходимо один раз загрузить русскую модель Vosk (около 45 МБ). Аудио останется на телефоне."
                    else "Для локального распознавания английского языка необходимо один раз загрузить английскую модель Vosk (около 40 МБ). Аудио останется на телефоне.")
                if (progress != null) {
                    LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                    Text("Загрузка модели распознавания речи · $progress%")
                }
                if (error != null && needsModel && progress == null) Text(error, color = Bad)
            }
        },
        confirmButton = {
            if (progress == null) Button(onClick = if (needsModel) download else begin) {
                Text(if (needsModel) "Загрузить модель" else "Начать прослушивание")
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("Отмена") } }
    )
}
