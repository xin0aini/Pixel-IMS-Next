package io.github.xin0aini.pixelimsnext

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.cos
import kotlin.math.sin

/** Compose rendering layer. All logic stays in MainActivity / PrivService. */
object ComposeUi {

    class UiState {
        var status by mutableStateOf<String?>(null)
        var message by mutableStateOf<String?>(null)
        var log by mutableStateOf("")
        var shizukuText by mutableStateOf("")
        var shizukuOk by mutableStateOf(false)
        var themeId by mutableStateOf("pinkblue")
        var splash by mutableStateOf(false)
        var latencyRunning by mutableStateOf(false)
        var latency by mutableStateOf<String?>(null)
        // Optimistic switch state: key -> desired value while the async
        // operation is in flight. Lives here (not in SwitchRow remember)
        // so status polls, recomposition and LazyColumn disposal cannot
        // reset it; cleared on failure (rebound) or when status confirms.
        val pending = mutableStateMapOf<String, Boolean>()
    }

    @JvmStatic fun createState(): Any = UiState()
    private fun st(o: Any) = o as UiState
    @JvmStatic fun setStatus(o: Any, v: String?) { st(o).status = v }
    @JvmStatic fun setMessage(o: Any, v: String?) { st(o).message = v }
    @JvmStatic fun setLog(o: Any, v: String) { st(o).log = v }
    @JvmStatic fun setShizuku(o: Any, text: String, ok: Boolean) {
        st(o).shizukuText = text; st(o).shizukuOk = ok
    }
    @JvmStatic fun setThemeId(o: Any, v: String) { st(o).themeId = v }
    @JvmStatic fun setSplash(o: Any, v: Boolean) { st(o).splash = v }
    @JvmStatic fun setLatencyRunning(o: Any, v: Boolean) {
        st(o).latencyRunning = v; if (v) st(o).latency = null
    }
    @JvmStatic fun setLatency(o: Any, v: String) {
        st(o).latencyRunning = false; st(o).latency = v
    }
    @JvmStatic fun setPending(o: Any, key: String, desired: Boolean) {
        st(o).pending[key] = desired
    }
    @JvmStatic fun clearPending(o: Any, key: String) {
        st(o).pending.remove(key)
    }
    @JvmStatic fun clearAllPending(o: Any) {
        st(o).pending.clear()
    }

    private data class Pal(
        val bg: Color, val card: Color, val accent: Color, val row: Color,
        val trackOn: Color, val trackOff: Color, val text: Color, val sub: Color,
        val ok: Color, val bad: Color, val night: Boolean
    )

    private fun pal(a: MainActivity): Pal {
        val night = a.nightMode()
        return Pal(
            bg = Color(a.paletteColor(0)), card = Color(a.paletteColor(1)),
            accent = Color(a.paletteColor(2)), row = Color(a.paletteColor(3)),
            trackOn = Color(a.paletteColor(4)), trackOff = Color(a.paletteColor(5)),
            text = if (night) Color(0xFFF5EEF0) else Color(0xFF2B211D),
            sub = if (night) Color(0xFFB8A8AE) else Color(0xFF8A767E),
            ok = Color(0xFF1FA463), bad = Color(0xFFD64541), night = night
        )
    }

    /** Non-composable entry point callable from Java. */
    @JvmStatic fun setAppContent(activity: MainActivity) {
        activity.setContent { App(activity) }
    }

    // Same geometry as launcher icon (ic_launcher_foreground/background):
    // deep-space backdrop, aurora orbit ring, node at -45 deg, white handset.
    private val handsetPath by lazy {
        PathParser().parsePathString(
            "M6.62 10.79c1.44 2.83 3.76 5.14 6.59 6.59l2.2-2.2c.27-.27.67-.36 1.02-.24" +
            " 1.12.37 2.33.57 3.57.57.55 0 1 .45 1 1V20c0 .55-.45 1-1 1-9.39 0-17-7.61-17-17" +
            " 0-.55.45-1 1-1h3.5c.55 0 1 .45 1 1 0 1.25.2 2.45.57 3.57.11.35.03.74-.25 1.02l-2.2 2.2z"
        ).toPath()
    }

    private fun DrawScope.drawOrbitIcon(angle: Float = 0f) {
        val c = center; val r = size.minDimension * 34f / 108f
        val cols = listOf(0xFF39D3E9, 0xFF59B7F8, 0xFF8188FE, 0xFFB388FF,
            0xFFF2789F, 0xFFFF9E7A, 0xFF7FE0B2, 0xFF34D9E1).map { Color(it) }
        for (i in 0 until 24) {
            val col = lerp(cols[i * cols.size / 24], cols[(i * cols.size / 24 + 1) % cols.size],
                (i % 3) / 3f)
            drawArc(col.copy(alpha = 0.28f), angle + i * 15f, 13f, false,
                Offset(c.x - r, c.y - r), Size(r * 2, r * 2),
                style = Stroke(size.minDimension * 7f / 108f, cap = StrokeCap.Round))
            drawArc(col, angle + i * 15f, 13f, false,
                Offset(c.x - r, c.y - r), Size(r * 2, r * 2),
                style = Stroke(size.minDimension * 3.2f / 108f, cap = StrokeCap.Round))
        }
        val na = Math.toRadians((angle - 45).toDouble())
        val node = Offset(c.x + (r * cos(na)).toFloat(), c.y + (r * sin(na)).toFloat())
        drawCircle(Color(0xFF67E8F9).copy(alpha = 0.35f), size.minDimension * 5.2f / 108f, node)
        drawCircle(Color(0xFFEAFBFF), size.minDimension * 2.7f / 108f, node)
        val hs = size.minDimension * 1.6f / 108f
        withTransform({
            translate(c.x - 12f * hs, c.y - 12f * hs); scale(hs, hs, Offset.Zero)
        }) { drawPath(handsetPath, Color.White) }
    }

    @Composable
    private fun OrbitIcon(modifier: Modifier = Modifier) {
        Box(modifier.clip(RoundedCornerShape(28))
            .background(Brush.linearGradient(
                listOf(Color(0xFF12244A), Color(0xFF0A1730), Color(0xFF040A18))))) {
            Canvas(Modifier.fillMaxSize()) { drawOrbitIcon() }
        }
    }

    @Composable
    fun App(a: MainActivity) {
        val s = st(a.uiState)
        // Re-read palette when theme changes.
        val themeId = s.themeId
        val p = remember(themeId, a.nightMode()) { pal(a) }
        var splashDone by remember { mutableStateOf(!s.splash) }
        MaterialTheme(
            colorScheme = if (p.night) darkColorScheme(
                primary = p.accent, background = p.bg, surface = p.card
            ) else lightColorScheme(
                primary = p.accent, background = p.bg, surface = p.card
            )
        ) {
            Box(Modifier.fillMaxSize()) {
                Main(a, s, p)
                AnimatedVisibility(
                    visible = !splashDone,
                    exit = fadeOut(tween(350))
                ) {
                    Splash(a) { splashDone = true }
                }
            }
        }
    }

    @Composable
    private fun Splash(a: MainActivity, done: () -> Unit) {
        val anim = a.animOn()
        val rot = rememberInfiniteTransition(label = "orbit")
        val angle by rot.animateFloat(
            0f, 360f,
            infiniteRepeatable(tween(1400, easing = LinearEasing)), label = "angle"
        )
        var titleIn by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            delay(if (anim) 500 else 0); titleIn = true
            delay(if (anim) 1050 else 0); done()
        }
        Box(
            Modifier.fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color(0xFF120E1E), Color(0xFF241430), Color(0xFF0E2233))))
                .clickable { done() },
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Canvas(Modifier.size(150.dp)) {
                    val c = center; val r = size.minDimension / 2.6f
                    // particles converging
                    for (i in 0 until 28) {
                        val t = ((angle / 360f) + i / 28f) % 1f
                        val ang = i * 2.39996
                        val dist = r * (1.5f - t)
                        drawCircle(
                            Color.White.copy(alpha = t * 0.8f), 2.5f,
                            Offset(c.x + (dist * cos(ang)).toFloat(), c.y + (dist * sin(ang)).toFloat())
                        )
                    }
                    // same deep-space orbit icon as launcher / header, ring rotating
                    drawOrbitIcon(angle)
                }
                Spacer(Modifier.height(18.dp))
                AnimatedVisibility(titleIn, enter = fadeIn(tween(500)) + slideInVertically(tween(500)) { it / 2 }) {
                    Text(
                        buildAnnotatedString {
                            append("Pixel IMS ")
                            withStyle(SpanStyle(brush = Brush.horizontalGradient(
                                listOf(Color(0xFFF2789F), Color(0xFF6FC0F2))))) { append("Next") }
                        },
                        color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }

    private fun subsOf(status: String?): List<JSONObject> {
        if (status == null) return emptyList()
        val arr = try { JSONObject(status).optJSONArray("subs") } catch (e: Exception) { null }
            ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    @Composable
    private fun Main(a: MainActivity, s: UiState, p: Pal) {
        val status = s.status
        val subs = remember(status) { subsOf(status) }
        var tab by remember { mutableIntStateOf(0) }
        val tabCount = subs.size + 2
        if (tab >= tabCount) tab = 0
        val bgBrush = if (p.night) Brush.verticalGradient(
            listOf(p.bg, p.row.copy(alpha = 0.55f), p.bg)
        ) else Brush.verticalGradient(
            listOf(Color(0xFFF9C9D8), Color(0xFFFDE7EE), Color(0xFFDCEEFF), Color(0xFFF5F7FF))
        )
        Box(Modifier.fillMaxSize().background(bgBrush)) {
            Column(Modifier.fillMaxSize()) {
                Header(a, s, p, showBadge = tab == 0)
                Box(Modifier.weight(1f)) {
                    AnimatedContent(
                        targetState = tab,
                        transitionSpec = {
                            val dir = if (targetState > initialState) 1 else -1
                            (slideInHorizontally(tween(240, easing = FastOutSlowInEasing)) { dir * it / 3 } +
                                fadeIn(tween(240))) togetherWith
                                (slideOutHorizontally(tween(240)) { -dir * it / 3 } + fadeOut(tween(180)))
                        },
                        label = "tab"
                    ) { t ->
                        when {
                            t == 0 -> Home(a, s, p, subs)
                            t == tabCount - 1 -> LogPage(a, s, p)
                            else -> {
                                val sub = subs.getOrNull(t - 1)
                                if (sub == null) MessageCard(p, stringResource(R.string.sim_empty))
                                else SimPage(a, s, p, sub)
                            }
                        }
                    }
                }
                TabBar(a, p, subs, tab) { tab = it }
            }
        }
    }

    @Composable
    private fun Header(a: MainActivity, s: UiState, p: Pal, showBadge: Boolean) {
        var themeSheet by remember { mutableStateOf(false) }
        var langSheet by remember { mutableStateOf(false) }
        Column(
            Modifier.fillMaxWidth().statusBarsPadding()
                .padding(horizontal = 20.dp, vertical = 10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OrbitIcon(Modifier.size(52.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        buildAnnotatedString {
                            append("Pixel IMS ")
                            withStyle(SpanStyle(brush = Brush.horizontalGradient(
                                listOf(Color(0xFFF2789F), Color(0xFF3E9BE0))))) { append("Next") }
                        },
                        fontSize = 25.sp, fontWeight = FontWeight.Bold, color = p.text,
                        maxLines = 1
                    )
                    Text(stringResource(R.string.app_subtitle_preview),
                        fontSize = 13.sp, color = p.sub, maxLines = 1)
                }
                Column(horizontalAlignment = Alignment.End,
                    modifier = Modifier.padding(end = 8.dp)) {
                    if (showBadge && s.shizukuText.isNotEmpty()) {
                        Pressable(onClick = { a.onShizukuBadge() }) {
                            Row(
                                Modifier.clip(RoundedCornerShape(50))
                                    .background(if (s.shizukuOk) Color(0xFFE2F5EA) else Color(0xFFFBE7E2))
                                    .height(28.dp).padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(Modifier.size(8.dp).clip(CircleShape)
                                    .background(if (s.shizukuOk) p.ok else p.bad))
                                Spacer(Modifier.width(6.dp))
                                Text("Shizuku · ${s.shizukuText}", fontSize = 12.sp,
                                    color = if (s.shizukuOk) Color(0xFF147A45) else p.bad,
                                    fontWeight = FontWeight.SemiBold)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                    Pressable(onClick = { themeSheet = true }) {
                        Row(
                            Modifier.clip(RoundedCornerShape(50))
                                .background(p.card.copy(alpha = 0.85f))
                                .height(28.dp).padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(Modifier.size(14.dp).clip(CircleShape)
                                .background(Brush.linearGradient(listOf(p.accent, p.trackOn))))
                            Spacer(Modifier.width(6.dp))
                            Text(a.themeLabelPublic(), fontSize = 12.sp, color = p.text,
                                maxLines = 1)
                            Spacer(Modifier.width(4.dp))
                            Icon(AppIcons.Palette, null, Modifier.size(14.dp), tint = p.sub)
                        }
                    }
                }
                // Language: vertical pill at the far right, same total height
                // as the Shizuku + theme pills stacked beside it.
                Pressable(onClick = { langSheet = true }) {
                    Column(
                        Modifier.width(44.dp).height(if (showBadge && s.shizukuText.isNotEmpty()) 62.dp else 28.dp)
                            .clip(RoundedCornerShape(50))
                            .background(p.card.copy(alpha = 0.85f))
                            .padding(vertical = 7.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(AppIcons.Public, null, Modifier.size(16.dp), tint = p.accent)
                        Spacer(Modifier.height(3.dp))
                        Text(stringResource(R.string.language), fontSize = 11.sp,
                            color = p.text, maxLines = 1)
                    }
                }
            }
        }
        if (themeSheet) ThemeSheet(a, p) { themeSheet = false }
        if (langSheet) LanguageSheet(a, p) { langSheet = false }
    }

    // ---- shared components ----

    @Composable
    private fun Pressable(modifier: Modifier = Modifier, onClick: () -> Unit,
                          content: @Composable () -> Unit) {
        val src = remember { MutableInteractionSource() }
        val pressed by src.collectIsPressedAsState()
        val scale by animateFloatAsState(if (pressed) 0.96f else 1f,
            spring(dampingRatio = 0.55f, stiffness = 500f), label = "press")
        Box(modifier.scale(scale).clickable(src, null, onClick = onClick)) { content() }
    }

    @Composable
    private fun Entrance(index: Int, content: @Composable () -> Unit) {
        var shown by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { delay(index * 70L); shown = true }
        val alpha by animateFloatAsState(if (shown) 1f else 0f, tween(260), label = "in")
        val off by animateFloatAsState(if (shown) 0f else 26f,
            spring(dampingRatio = 0.8f, stiffness = 300f), label = "up")
        Box(Modifier.alpha(alpha).offset(y = off.dp)) { content() }
    }

    // Capsule ("pill") tile entrance: staggered elastic pop + rise.
    @Composable
    private fun PillEntrance(index: Int, modifier: Modifier = Modifier,
                             content: @Composable () -> Unit) {
        var shown by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { delay(index * 55L); shown = true }
        val scale by animateFloatAsState(if (shown) 1f else 0.72f,
            spring(dampingRatio = 0.52f, stiffness = 420f), label = "pillScale")
        val alpha by animateFloatAsState(if (shown) 1f else 0f, tween(220), label = "pillAlpha")
        val off by animateFloatAsState(if (shown) 0f else 18f,
            spring(dampingRatio = 0.62f, stiffness = 380f), label = "pillUp")
        Box(modifier.alpha(alpha).offset(y = off.dp).scale(scale)) { content() }
    }

    private data class TileItem(val title: String, val sub: String, val selected: Boolean,
                                val subColor: Color? = null)

    @Composable
    private fun GlassCard(p: Pal, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
        Column(
            modifier.fillMaxWidth()
                .shadow(10.dp, RoundedCornerShape(28.dp), clip = false)
                .clip(RoundedCornerShape(28.dp))
                .background(Brush.verticalGradient(listOf(
                    p.card.copy(alpha = 0.96f), p.card.copy(alpha = 0.88f))))
                .border(1.dp, Color.White.copy(alpha = if (p.night) 0.08f else 0.65f),
                    RoundedCornerShape(28.dp))
                .padding(18.dp),
            content = content
        )
    }

    @Composable
    private fun IconBlock(p: Pal, icon: ImageVector) {
        Box(
            Modifier.size(46.dp).shadow(3.dp, RoundedCornerShape(14.dp))
                .clip(RoundedCornerShape(14.dp)).background(p.card),
            contentAlignment = Alignment.Center
        ) { Icon(icon, null, Modifier.size(24.dp), tint = p.accent) }
    }

    @Composable
    private fun FancySwitch(p: Pal, checked: Boolean, onChange: (Boolean) -> Unit) {
        val src = remember { MutableInteractionSource() }
        val pressed by src.collectIsPressedAsState()
        val thumbX by animateFloatAsState(if (checked) 22f else 2f,
            spring(dampingRatio = 0.6f, stiffness = 450f), label = "thumb")
        val track by animateColorAsState(if (checked) p.trackOn else p.trackOff,
            tween(200), label = "track")
        val glow by animateFloatAsState(if (checked) 0.35f else 0f, tween(240), label = "glow")
        Box(
            Modifier.width(52.dp).height(30.dp)
                .scale(if (pressed) 0.94f else 1f)
                .clip(RoundedCornerShape(50))
                .background(track)
                .border(1.dp, p.trackOn.copy(alpha = glow), RoundedCornerShape(50))
                .clickable(src, null) { onChange(!checked) }
        ) {
            Box(
                Modifier.offset(x = thumbX.dp, y = 2.dp).size(26.dp)
                    .shadow(2.dp, CircleShape).clip(CircleShape).background(Color.White)
            )
        }
    }

    @Composable
    private fun SwitchRow(
        s: UiState, key: String, p: Pal, icon: ImageVector, title: String, hint: String?,
        checked: Boolean, pendingTimeoutMs: Long = 30_000L,
        onChange: (Boolean) -> Unit
    ) {
        // While an operation is in flight, show the desired value and
        // ignore status polls / transient read-backs. Pending is cleared
        // by MainActivity on failure (switch rebounds to `checked`), or
        // here once status confirms the desired value. The timeout is a
        // safety net so a lost callback cannot pin the switch forever.
        val pendingValue = s.pending[key]
        val shown = pendingValue ?: checked
        LaunchedEffect(pendingValue, checked) {
            if (pendingValue != null && checked == pendingValue) {
                s.pending.remove(key)
            }
        }
        LaunchedEffect(pendingValue) {
            if (pendingValue != null) {
                delay(pendingTimeoutMs)
                if (s.pending[key] == pendingValue) s.pending.remove(key)
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(vertical = 4.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Brush.horizontalGradient(listOf(p.row, p.row.copy(alpha = 0.72f))))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconBlock(p, icon)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = p.text)
                if (!hint.isNullOrEmpty()) Text(hint, fontSize = 13.sp, color = p.sub)
            }
            Spacer(Modifier.width(8.dp))
            FancySwitch(p, shown) { onChange(it) }
        }
    }

    @Composable
    private fun SelectRow(
        p: Pal, icon: ImageVector, title: String, hint: String, onClick: () -> Unit
    ) {
        Pressable(onClick = onClick) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(Brush.horizontalGradient(listOf(p.row, p.row.copy(alpha = 0.72f))))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconBlock(p, icon)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = p.text)
                    Text(hint, fontSize = 13.sp, color = p.sub)
                }
                Icon(AppIcons.ChevronRight, null, tint = p.sub)
            }
        }
    }

    @Composable
    private fun GradientButton(text: String, icon: ImageVector?, modifier: Modifier, onClick: () -> Unit) {
        Pressable(modifier, onClick = onClick) {
            Row(
                Modifier.fillMaxWidth().height(54.dp).clip(RoundedCornerShape(50))
                    .background(Brush.horizontalGradient(listOf(
                        Color(0xFFF2789F), Color(0xFFC86DD7), Color(0xFF8E7CE8))))
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                if (icon != null) {
                    Icon(icon, null, Modifier.size(20.dp), tint = Color.White)
                    Spacer(Modifier.width(8.dp))
                }
                Text(text, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        }
    }

    @Composable
    private fun SoftButton(p: Pal, text: String, icon: ImageVector?, modifier: Modifier, onClick: () -> Unit) {
        Pressable(modifier, onClick = onClick) {
            Row(
                Modifier.fillMaxWidth().height(54.dp).clip(RoundedCornerShape(50))
                    .background(p.card.copy(alpha = 0.92f))
                    .border(1.dp, p.row, RoundedCornerShape(50))
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                if (icon != null) {
                    Icon(icon, null, Modifier.size(19.dp), tint = p.text)
                    Spacer(Modifier.width(8.dp))
                }
                Text(text, color = p.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }

    // Two icons side by side: a 5G signal icon (bars + 5G label) and a
    // Wi-Fi Calling icon (handset with Wi-Fi arcs at its upper right),
    // both lighting up segment by segment.
    @Composable
    private fun SignalGroup(p: Pal, techLabel: String, active: Boolean) {
        val t = rememberInfiniteTransition(label = "sig")
        val phase by t.animateFloat(0f, 4f,
            infiniteRepeatable(tween(1600, easing = LinearEasing)), label = "phase")
        val col = if (active) Color(0xFF3E9BE0) else p.sub
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 5G signal: four bars lighting in sequence
            Canvas(Modifier.size(width = 22.dp, height = 20.dp)) {
                val bw = size.width * 0.16f
                for (i in 0 until 4) {
                    val h = size.height * (0.30f + i * 0.22f)
                    val a = if (phase > i - 0.5f) 1f else 0.3f
                    drawRoundRect(col.copy(alpha = a),
                        Offset(i * bw * 1.55f, size.height - h),
                        Size(bw, h), androidx.compose.ui.geometry.CornerRadius(2f, 2f))
                }
            }
            if (techLabel.isNotEmpty()) {
                Spacer(Modifier.width(2.dp))
                Text(techLabel, fontSize = 12.sp,
                    fontWeight = FontWeight.Bold, color = p.accent)
            }
            Spacer(Modifier.width(8.dp))
            // Wi-Fi Calling: handset with Wi-Fi arcs rising from its top right
            Box(Modifier.size(24.dp)) {
                Icon(Icons.Filled.Phone, null,
                    Modifier.size(17.dp).align(Alignment.BottomStart), tint = col)
                Canvas(Modifier.size(15.dp).align(Alignment.TopEnd)) {
                    val cx = size.width * 0.30f
                    val cy = size.height * 0.78f
                    for (i in 0 until 3) {
                        val r = size.minDimension * (0.24f + i * 0.26f)
                        val a = if (phase > i) 1f else 0.3f
                        drawArc(col.copy(alpha = a), 215f, 110f, false,
                            Offset(cx - r, cy - r), Size(r * 2, r * 2),
                            style = Stroke(3f, cap = StrokeCap.Round))
                    }
                    drawCircle(col, 2.2f, Offset(cx, cy))
                }
            }
        }
    }

    @Composable
    private fun MessageCard(p: Pal, msg: String) {
        Box(Modifier.fillMaxSize().padding(20.dp)) {
            GlassCard(p) { Text(msg, fontSize = 15.sp, color = p.text) }
        }
    }

    // ---- home ----

    @Composable
    private fun Home(a: MainActivity, s: UiState, p: Pal, subs: List<JSONObject>) {
        val status = s.status
        if (status == null) {
            MessageCard(p, s.message ?: stringResource(R.string.shizuku_connecting))
            return
        }
        val root = remember(status) { try { JSONObject(status) } catch (e: Exception) { JSONObject() } }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item { Entrance(0) { StatusCard(a, p, root, subs) } }
            item { Entrance(1) { QuickCard(a, s, p, root, subs) } }
            item { Entrance(2) { NetworkCard(a, s, p, root) } }
            item { Entrance(3) { VpnCard(a, p, root) } }
            item { Spacer(Modifier.height(6.dp)) }
        }
    }

    @Composable
    private fun StatusCard(a: MainActivity, p: Pal, root: JSONObject, subs: List<JSONObject>) {
        // Only a SIM that wants Wi-Fi Calling can raise the red banner;
        // SIMs that do not use it (cellular VoLTE is fine) stay green.
        val target = subs.firstOrNull {
            !it.optBoolean("isDefaultData") && a.wfcWanted(it)
        } ?: subs.firstOrNull { !it.optBoolean("isDefaultData") }
        val dataSim = subs.firstOrNull { it.optBoolean("isDefaultData") }
        GlassCard(p) {
            if (target == null) {
                Text("✗  " + stringResource(R.string.banner_no_sim),
                    fontSize = 16.sp, fontWeight = FontWeight.Bold, color = p.bad)
                return@GlassCard
            }
            val tech = target.optInt("imsTech", -1)
            val ok = a.bannerOk(target)
            val techLabel = when {
                subs.any { it.optInt("imsTech", -1) == 3 } -> "5G"
                subs.any { it.optInt("imsTech", -1) == 0 } -> "4G"
                else -> "5G"
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                // breathing check circle
                val t = rememberInfiniteTransition(label = "breath")
                val scale by t.animateFloat(1f, if (ok && a.animOn()) 1.07f else 1f,
                    infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "bs")
                val halo by t.animateFloat(0.12f, if (ok && a.animOn()) 0.3f else 0.12f,
                    infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "halo")
                Box(contentAlignment = Alignment.Center) {
                    Box(Modifier.size(72.dp).clip(CircleShape)
                        .background((if (ok) p.ok else p.bad).copy(alpha = halo)))
                    Box(
                        Modifier.size(58.dp).scale(scale).clip(CircleShape)
                            .background(Brush.linearGradient(listOf(
                                if (ok) Color(0xFF2ECC71) else Color(0xFFE57373),
                                if (ok) Color(0xFF1FA463) else p.bad))),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(if (ok) Icons.Filled.Check else AppIcons.PriorityHigh,
                            null, Modifier.size(32.dp), tint = Color.White)
                    }
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (ok) stringResource(R.string.banner_ok)
                            else stringResource(R.string.banner_bad, target.optString("name")),
                            fontSize = 21.sp, fontWeight = FontWeight.Bold, color = p.text
                        )
                        Spacer(Modifier.width(8.dp))
                        SignalGroup(p, techLabel, ok)
                    }
                    Text(stringResource(R.string.status_subtitle), fontSize = 13.sp, color = p.sub)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Pill(p, stringResource(
                            if (target.optBoolean("imsRegistered")) R.string.badge_ims_on
                            else R.string.badge_ims_off),
                            target.optBoolean("imsRegistered"))
                        if (target.optBoolean("imsRegistered") && (tech == 1 || tech == 2))
                            Pill(p, if (tech == 2)
                            stringResource(R.string.via_cross_sim, dataSim?.optString("name") ?: "?")
                            else stringResource(R.string.via_wifi), true)
                    }
                }
            }
            // feature capsules
            val caps = listOf("volte" to Icons.Filled.Phone, "vowifi" to AppIcons.Wifi,
                "vonr" to AppIcons.SignalCellularAlt, "crossSimCarrier" to AppIcons.SimCard)
            val effAll = subs.joinToString(" · ") { it.optString("effectiveFeatures", "") }
            Spacer(Modifier.height(12.dp))
            FlowRowCapsules(p, caps.filter { effAll.contains(it.first) }
                .map { a.featureShortPublic(it.first) to it.second })
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = p.row)
            subs.forEach { o ->
                val eff = o.optString("effectiveFeatures", "")
                if (eff.isNotEmpty()) {
                    Row(Modifier.padding(top = 8.dp)) {
                        Box(Modifier.clip(RoundedCornerShape(8.dp)).background(p.row)
                            .padding(horizontal = 8.dp, vertical = 3.dp)) {
                            Text(o.optString("name"), fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold, color = p.text)
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            eff.split(" · ").joinToString(" · ") { a.featureShortPublic(it.trim()) },
                            fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = p.ok,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
            val problems = remember(root.toString()) { a.problemsFor(root.toString()).toList() }
            problems.forEach {
                Text("·  $it", fontSize = 13.sp, color = p.text,
                    modifier = Modifier.padding(top = 5.dp))
            }
        }
    }

    @Composable
    private fun Pill(p: Pal, text: String, ok: Boolean) {
        Box(Modifier.clip(RoundedCornerShape(50))
            .background(if (ok) Color(0xFFE2F5EA) else Color(0xFFFBE7E2))
            .padding(horizontal = 10.dp, vertical = 4.dp)) {
            Text(text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                color = if (ok) Color(0xFF147A45) else p.bad)
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun FlowRowCapsules(p: Pal, items: List<Pair<String, ImageVector>>) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items.forEach { (label, icon) ->
                Row(
                    Modifier.clip(RoundedCornerShape(50))
                        .background(Color(0xFFE7F7EE))
                        .border(1.dp, Color(0xFFBDE8CF), RoundedCornerShape(50))
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(icon, null, Modifier.size(16.dp), tint = Color(0xFF1FA463))
                    Spacer(Modifier.width(6.dp))
                    Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF147A45))
                }
            }
        }
    }

    @Composable
    private fun QuickCard(a: MainActivity, s: UiState, p: Pal, root: JSONObject, subs: List<JSONObject>) {
        var countrySheet by remember { mutableStateOf(false) }
        var factoryConfirm by remember { mutableStateOf(false) }
        var autoApply by remember { mutableStateOf(a.prefBool("autoApply", false)) }
        var autoUpdate by remember { mutableStateOf(a.prefBool("autoUpdate", true)) }
        val iwlan = root.optBoolean("vpnByGoogleExcludesIwlan")
        val onCount = listOf(iwlan, autoApply, autoUpdate).count { it }
        Column {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.quick_settings), fontSize = 18.sp,
                    fontWeight = FontWeight.Bold, color = p.text, modifier = Modifier.weight(1f))
                Text(stringResource(R.string.enabled_count, onCount, 3),
                    fontSize = 13.sp, color = p.sub)
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                GradientButton(stringResource(R.string.enable_selected), AppIcons.Bolt,
                    Modifier.weight(1f)) { a.enableSelectedNow() }
                SoftButton(p, stringResource(R.string.factory_reset), AppIcons.RestartAlt,
                    Modifier.weight(1f)) { factoryConfirm = true }
            }
            Spacer(Modifier.height(10.dp))
            GlassCard(p) {
                SelectRow(p, AppIcons.MusicNote, stringResource(R.string.tiktok_country),
                    stringResource(R.string.tiktok_country_hint,
                        "${a.tiktokCountryLabel()} (${a.tiktokCountryCode()})")) {
                    countrySheet = true
                }
                SwitchRow(s, "home:iwlan", p, AppIcons.Shield, stringResource(R.string.iwlan_excluded),
                    stringResource(R.string.iwlan_excluded_hint), iwlan) { a.toggleIwlan(it) }
                SwitchRow(s, "home:autoApply", p, AppIcons.AutoAwesome, stringResource(R.string.auto_apply),
                    stringResource(R.string.auto_apply_hint), autoApply) {
                    autoApply = it; a.toggleAutoApply(it)
                }
                SoftButton(p, stringResource(R.string.auto_apply_now), null,
                    Modifier.fillMaxWidth()) { a.applyLastNow() }
                Spacer(Modifier.height(6.dp))
                SwitchRow(s, "home:autoUpdate", p, AppIcons.Download, stringResource(R.string.auto_update),
                    stringResource(R.string.auto_update_hint, BuildConfig.VERSION_NAME),
                    autoUpdate) { autoUpdate = it; a.toggleAutoUpdate(it) }
                SoftButton(p, stringResource(R.string.check_update), null,
                    Modifier.fillMaxWidth()) { a.checkUpdateNow() }
            }
        }
        if (countrySheet) CountrySheet(a, p) { countrySheet = false }
        if (factoryConfirm) {
            AlertDialog(
                onDismissRequest = { factoryConfirm = false },
                title = { Text(stringResource(R.string.factory_confirm_title)) },
                text = { Text(stringResource(R.string.factory_confirm_message)) },
                confirmButton = {
                    TextButton(onClick = { factoryConfirm = false; a.factoryResetNow() }) {
                        Text(stringResource(R.string.factory_reset))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { factoryConfirm = false }) {
                        Text(stringResource(android.R.string.cancel))
                    }
                }
            )
        }
    }

    @Composable
    private fun NetworkCard(a: MainActivity, s: UiState, p: Pal, root: JSONObject) {
        var sheet by remember { mutableStateOf(false) }
        val preset = root.optString("captivePortalPreset", "default")
        GlassCard(p) {
            Text(stringResource(R.string.section_network), fontSize = 17.sp,
                fontWeight = FontWeight.Bold, color = p.text)
            Spacer(Modifier.height(8.dp))
            SelectRow(p, AppIcons.Public, stringResource(R.string.captive_portal_fix),
                stringResource(R.string.captive_portal_preset_current,
                    CaptivePresets.NAMES[CaptivePresets.indexOf(preset)])) { sheet = true }
            SoftButton(p,
                if (s.latencyRunning) stringResource(R.string.captive_latency_testing)
                else stringResource(R.string.captive_latency_test),
                AppIcons.Speed, Modifier.fillMaxWidth()) {
                sheet = true
                if (!s.latencyRunning) a.testCaptiveLatency()
            }
        }
        if (sheet) CaptiveSheet(a, s, p, preset) { sheet = false }
    }

    // Carrier-list input styled to the porcelain theme: large rounded corners,
    // soft pink-to-porcelain fill, pink-blue gradient border that thickens and
    // brightens on focus. Multi-line; packages split on commas/whitespace.
    @Composable
    private fun CarrierListField(p: Pal, value: String, onChange: (String) -> Unit) {
        var focused by remember { mutableStateOf(false) }
        val borderAlpha by animateFloatAsState(
            if (focused) 1f else 0.45f, tween(180), label = "fieldBorder")
        val borderWidth by animateDpAsState(
            if (focused) 2.dp else 1.dp, tween(180), label = "fieldWidth")
        val shape = RoundedCornerShape(20.dp)
        Box(
            Modifier.fillMaxWidth()
                .shadow(if (focused) 6.dp else 2.dp, shape,
                    ambientColor = p.accent.copy(alpha = 0.25f),
                    spotColor = p.accent.copy(alpha = 0.25f))
                .clip(shape)
                .background(Brush.verticalGradient(
                    listOf(p.row.copy(alpha = if (p.night) 0.55f else 0.75f),
                        p.card.copy(alpha = if (p.night) 0.85f else 0.95f))))
                .border(borderWidth, Brush.linearGradient(
                    listOf(p.accent.copy(alpha = borderAlpha),
                        p.trackOn.copy(alpha = borderAlpha))), shape)
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            BasicTextField(
                value = value, onValueChange = onChange,
                modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp)
                    .onFocusChanged { focused = it.isFocused },
                textStyle = TextStyle(color = p.text, fontSize = 13.sp,
                    lineHeight = 19.sp, fontFamily = FontFamily.Monospace),
                cursorBrush = SolidColor(p.accent),
                minLines = 3,
                decorationBox = { inner ->
                    Box {
                        if (value.isEmpty()) {
                            Text(stringResource(R.string.carrier_list_placeholder),
                                fontSize = 13.sp, lineHeight = 19.sp,
                                color = p.sub.copy(alpha = 0.8f))
                        }
                        inner()
                    }
                }
            )
        }
    }

    @Composable
    private fun VpnCard(a: MainActivity, p: Pal, root: JSONObject) {
        var csv by remember { mutableStateOf(a.carrierCsvValue()) }
        GlassCard(p) {
            Text(stringResource(R.string.vpn), fontSize = 17.sp,
                fontWeight = FontWeight.Bold, color = p.text)
            val vpns = root.optJSONArray("vpns")
            if (vpns == null || vpns.length() == 0) {
                StatusRow(p, stringResource(R.string.current_vpn),
                    stringResource(R.string.none), true)
            } else {
                for (i in 0 until vpns.length()) {
                    val v = vpns.optJSONObject(i) ?: continue
                    Text(a.appLabelPublic(v.optString("owner", "?")),
                        fontSize = 14.sp, fontWeight = FontWeight.Bold, color = p.text,
                        modifier = Modifier.padding(top = 6.dp))
                    val bypass = !v.optBoolean("coversUid1000")
                    StatusRow(p, stringResource(R.string.iwlan_bypasses_vpn),
                        stringResource(if (bypass) R.string.yes else R.string.no), bypass)
                }
            }
            Spacer(Modifier.height(8.dp))
            HorizontalDivider(color = p.row)
            Text(stringResource(R.string.vpn_by_google_list), fontSize = 15.sp,
                fontWeight = FontWeight.Bold, color = p.text,
                modifier = Modifier.padding(top = 10.dp))
            if (!root.has("vpnExclusionError")) {
                Text(stringResource(R.string.carrier_list_hint), fontSize = 12.sp,
                    color = p.sub, modifier = Modifier.padding(vertical = 8.dp))
                CarrierListField(p, csv) { csv = it }
                Spacer(Modifier.height(8.dp))
                SoftButton(p, stringResource(R.string.carrier_list_button), null,
                    Modifier.fillMaxWidth()) { a.injectCarrier(csv) }
                val list = root.optJSONArray("exclusionList")
                val pkgs = mutableListOf<String>()
                if (list != null) for (i in 0 until list.length()) pkgs.add(list.optString(i))
                if (pkgs.remove(PrivService.IWLAN)) pkgs.add(0, PrivService.IWLAN)
                Text(
                    androidx.compose.ui.res.pluralStringResource(
                        R.plurals.excluded_count, pkgs.size, pkgs.size),
                    fontSize = 13.sp, color = p.sub, modifier = Modifier.padding(top = 12.dp))
                pkgs.forEach { pkg ->
                    val iwlan = pkg == PrivService.IWLAN
                    Row(
                        Modifier.fillMaxWidth().padding(top = 6.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (iwlan) p.row else Color.Transparent)
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AppIcon(pkg, p, iwlan)
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(if (iwlan) stringResource(R.string.iwlan_label)
                                else a.appLabelPublic(pkg),
                                fontSize = 14.sp, color = if (iwlan) p.accent else p.text,
                                fontWeight = if (iwlan) FontWeight.Bold else FontWeight.Normal)
                            Text(pkg, fontSize = 11.sp, color = p.sub)
                        }
                    }
                }
            }
        }
    }

    // Real app icons for the exclusion list, cached per package; the generic
    // Android glyph is only the loading/failure fallback.
    private val appIconCache = mutableMapOf<String, ImageBitmap?>()

    private fun loadAppIcon(context: android.content.Context, pkg: String): ImageBitmap? {
        if (appIconCache.containsKey(pkg)) return appIconCache[pkg]
        val bmp = try {
            val d = context.packageManager.getApplicationIcon(pkg)
            val size = 96
            val b = android.graphics.Bitmap.createBitmap(
                size, size, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(b)
            d.setBounds(0, 0, size, size)
            d.draw(canvas)
            b.asImageBitmap()
        } catch (e: Exception) {
            null
        }
        if (appIconCache.size > 64) appIconCache.clear()
        appIconCache[pkg] = bmp
        return bmp
    }

    @Composable
    private fun AppIcon(pkg: String, p: Pal, accent: Boolean) {
        val context = LocalContext.current
        val icon by produceState<ImageBitmap?>(appIconCache[pkg], pkg) {
            if (value == null) {
                value = withContext(Dispatchers.IO) { loadAppIcon(context, pkg) }
            }
        }
        val bmp = icon
        if (bmp != null) {
            Image(bmp, null,
                Modifier.size(28.dp).clip(RoundedCornerShape(7.dp)))
        } else {
            Icon(AppIcons.Android, null, Modifier.size(28.dp),
                tint = if (accent) p.accent else p.sub)
        }
    }

    @Composable
    private fun StatusRow(p: Pal, label: String, value: String, ok: Boolean) {
        Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
            Text(label, fontSize = 14.sp, color = p.text, modifier = Modifier.weight(1f))
            Text(value, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                color = if (ok) p.ok else p.bad)
        }
    }

    // ---- SIM page ----

    @Composable
    private fun SimPage(a: MainActivity, s: UiState, p: Pal, o: JSONObject) {
        val sub = o.optInt("subId")
        val isData = o.optBoolean("isDefaultData")
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Entrance(0) {
                    GlassCard(p) {
                        Text(
                            if (isData) stringResource(R.string.sim_data, o.optString("name"))
                            else o.optString("name"),
                            fontSize = 20.sp, fontWeight = FontWeight.Bold, color = p.text)
                        Text(stringResource(R.string.sim_meta, sub, o.optString("slot")),
                            fontSize = 12.sp, color = p.sub)
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.section_calling).uppercase(),
                            fontSize = 12.sp, fontWeight = FontWeight.Bold, color = p.accent)
                        if (!isData) {
                            SwitchRow(s, "sim:$sub:autoDataSwitch", p, AppIcons.SwapHoriz,
                                stringResource(R.string.auto_switch),
                                stringResource(R.string.auto_switch_hint),
                                o.optBoolean("autoDataSwitch")) {
                                a.toggleSimField(sub, "autoDataSwitch", it)
                            }
                            SwitchRow(s, "sim:$sub:networkBlock", p, AppIcons.CellTower,
                                stringResource(R.string.network_block),
                                stringResource(R.string.network_block_hint),
                                o.optBoolean("networkBlocked"), pendingTimeoutMs = 660_000L) {
                                a.toggleSimField(sub, "networkBlock", it)
                            }
                        }
                        SwitchRow(s, "sim:$sub:crossSim", p, AppIcons.SimCard, stringResource(R.string.cross_sim),
                            null, o.optBoolean("crossSim")) {
                            a.toggleSimField(sub, "crossSim", it)
                        }
                        if (!isData && o.has("wfcEnabled")) {
                            SwitchRow(s, "sim:$sub:wfcEnabled", p, AppIcons.Wifi, stringResource(R.string.wfc),
                                stringResource(R.string.wfc_hint),
                                o.optBoolean("wfcEnabled")) {
                                a.toggleSimField(sub, "wfcEnabled", it)
                            }
                            SwitchRow(s, "sim:$sub:wfcRoamingEnabled", p, AppIcons.Public,
                                stringResource(R.string.wfc_roaming),
                                stringResource(R.string.wfc_roaming_hint),
                                o.optBoolean("wfcRoamingEnabled")) {
                                a.toggleSimField(sub, "wfcRoamingEnabled", it)
                            }
                        }
                    }
                }
            }
            item {
                Entrance(1) { CarrierProfileCard(a, p, o) }
            }
            val feats = o.optJSONObject("features")
            if (feats != null) {
                item {
                    Entrance(2) {
                        GlassCard(p) {
                            Text(stringResource(R.string.section_ims).uppercase(),
                                fontSize = 12.sp, fontWeight = FontWeight.Bold, color = p.accent)
                            val eff = o.optString("effectiveFeatures", "")
                            if (eff.isNotEmpty()) {
                                Text(
                                    buildAnnotatedString {
                                        append(stringResource(R.string.effective_label))
                                        withStyle(SpanStyle(color = p.ok,
                                            fontWeight = FontWeight.Bold)) {
                                            append(eff.split(" · ").joinToString(" · ") {
                                                a.featureShortPublic(it.trim())
                                            })
                                        }
                                    },
                                    fontSize = 13.sp, color = p.sub,
                                    modifier = Modifier.padding(vertical = 6.dp))
                            }
                            a.featureIds().filter { feats.has(it) }.forEach { id ->
                                SwitchRow(s, "sim:$sub:feat:$id", p, featureIcon(id), a.featureLabelPublic(id),
                                    a.featureHintPublic(id), feats.optBoolean(id)) {
                                    a.toggleFeature(sub, id, it)
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            SoftButton(p, stringResource(R.string.reset_features), null,
                                Modifier.fillMaxWidth()) { a.resetFeatures(sub) }
                        }
                    }
                }
            }
            item {
                Entrance(3) {
                    GlassCard(p) {
                        if (o.has("crossSimAvailable")) {
                            val v = o.optBoolean("crossSimAvailable")
                            StatusRow(p, stringResource(R.string.carrier_allows),
                                stringResource(if (v) R.string.yes else R.string.no), v)
                        }
                        if (o.has("wfcAvailable")) {
                            val v = o.optBoolean("wfcAvailable")
                            StatusRow(p, stringResource(R.string.carrier_allows_wfc),
                                stringResource(if (v) R.string.yes else R.string.no), v)
                        }
                        if (!isData && o.has("servingOperator")) {
                            val serving = o.optString("servingOperator")
                            val abroad = WfcDiagnosis.isCampedAbroad(
                                o.optString("homeMcc", null), serving,
                                o.optBoolean("networkRoaming"))
                            StatusRow(p, stringResource(R.string.serving_network),
                                if (serving.isEmpty()) stringResource(R.string.none)
                                else serving + if (abroad)
                                    " · " + stringResource(R.string.roaming) else "",
                                !abroad)
                        }
                        val reg = o.optBoolean("imsRegistered")
                        StatusRow(p, stringResource(R.string.ims),
                            if (reg) a.imsTechPublic(o.optInt("imsTech", -1))
                            else stringResource(R.string.tech_none), reg)
                        val iw = o.optJSONObject("iwlan")
                        if (iw != null && !isData && a.wfcWanted(o)) {
                            val net = iw.optBoolean("networkConnected")
                            val epdg = iw.optBoolean("epdgConnected")
                            StatusRow(p, stringResource(R.string.iwlan_network),
                                stringResource(if (net) R.string.available else R.string.unavailable), net)
                            StatusRow(p, stringResource(R.string.epdg_tunnel),
                                if (epdg) stringResource(R.string.epdg_connected,
                                    iw.optString("ikeNetwork"))
                                else stringResource(R.string.epdg_disconnected), epdg)
                        }
                        Text(stringResource(R.string.pdn_diagnosis) + ": " +
                                a.pdnDiagnosisText(o),
                            fontSize = 13.sp,
                            color = if (a.pdnDiagnosisNeutral(o)) p.sub
                                else if (a.pdnDiagnosisOk(o)) p.ok else p.bad,
                            modifier = Modifier.padding(top = 6.dp))
                    }
                }
            }
            item { Spacer(Modifier.height(6.dp)) }
        }
    }

    // ---- carrier profile (built-in database, auto completion) ----

    @Composable
    private fun CarrierProfileCard(a: MainActivity, p: Pal, o: JSONObject) {
        val sub = o.optInt("subId")
        val mccMnc = o.optString("homeMcc") + o.optString("homeMnc")
        val ctx = LocalContext.current
        val match by produceState<CarrierDb.Match?>(null, sub, mccMnc,
            o.optString("spn"), o.optString("gid1"), o.optInt("carrierId", -1)) {
            value = withContext(Dispatchers.IO) {
                CarrierDb.match(ctx, mccMnc, o.optString("spn", null),
                    o.optString("gid1", null), o.optString("imsiPrefix", null),
                    o.optString("iccidPrefix", null), o.optInt("carrierId", -1))
            }
        }
        val dbSize by produceState(0) {
            value = withContext(Dispatchers.IO) { CarrierDb.size(ctx) }
        }
        GlassCard(p) {
            Text(stringResource(R.string.carrier_profile).uppercase(),
                fontSize = 12.sp, fontWeight = FontWeight.Bold, color = p.accent)
            Spacer(Modifier.height(6.dp))
            val m = match
            if (m == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = p.trackOn)
            } else {
                val prof = m.profile
                val title = prof?.displayName(o.optString("carrierName"))
                    ?: stringResource(R.string.carrier_generic_name)
                Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = p.text)
                val meta = listOfNotNull(
                    mccMnc.ifEmpty { null },
                    prof?.countryName()?.ifEmpty { null },
                    stringResource(when (m.kind) {
                        "mvno" -> R.string.carrier_match_mvno
                        "exact" -> R.string.carrier_match_exact
                        "carrierId" -> R.string.carrier_match_carrierid
                        "mccMnc" -> R.string.carrier_match_mccmnc
                        else -> R.string.carrier_match_generic
                    })
                ).joinToString(" · ")
                Text(meta, fontSize = 13.sp, color = p.sub)
                if (prof != null) {
                    val chips = mutableListOf<String>()
                    if (prof.flags.contains('i')) chips.add("IMS APN")
                    if (prof.flags.contains('x')) chips.add("XCAP")
                    if (prof.flags.contains('m')) chips.add("MMS")
                    if (prof.flags.contains('d')) chips.add("Internet")
                    if (prof.flags.contains('u')) chips.add("Hotspot")
                    if (prof.ccBool("volte")) chips.add("VoLTE")
                    if (prof.ccBool("wfc")) chips.add("VoWiFi")
                    if (prof.ccBool("vt")) chips.add("ViLTE")
                    if (prof.ccBool("vonr")) chips.add("VoNR")
                    if (prof.ccBool("ut")) chips.add("UT")
                    if (prof.ccBool("ussd")) chips.add("USSD")
                    if (prof.ccBool("crossSim")) chips.add("Cross-SIM")
                    if (chips.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        FlowRowCapsules(p, chips.map { it to Icons.Filled.Check })
                    }
                    val net = prof.apnFor("default")
                    val ims = prof.apnFor("ims")
                    if (net.isNotEmpty() || ims.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(stringResource(R.string.carrier_apn_line,
                            net.ifEmpty { "—" }, ims.ifEmpty { "—" }),
                            fontSize = 13.sp, color = p.sub)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(stringResource(R.string.carrier_profile_hint, dbSize),
                    fontSize = 12.sp, color = p.sub)
                // Completion status (phase 2+3): missing / observing /
                // verified / rolled back, plus manual undo.
                val fill = remember(o.toString()) {
                    try { JSONObject(a.carrierFillStateJson(o.toString())) }
                    catch (e: Exception) { JSONObject() }
                }
                val fillState = fill.optString("state", "idle")
                val fillMissing = fill.optInt("missing")
                val fillText = when {
                    fillState == "observing" ->
                        stringResource(R.string.carrier_fill_observing)
                    fillState == "verified" ->
                        stringResource(R.string.carrier_fill_verified)
                    fillState == "rolledback" ->
                        stringResource(R.string.carrier_fill_rolledback)
                    fillState == "failed" ->
                        stringResource(R.string.carrier_fill_failed)
                    fillMissing > 0 ->
                        stringResource(R.string.carrier_fill_missing, fillMissing)
                    fill.optString("confidence") == "low" ->
                        stringResource(R.string.carrier_fill_low)
                    else -> stringResource(R.string.carrier_fill_idle)
                }
                Spacer(Modifier.height(6.dp))
                Text(fillText, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                    color = if (fillState == "verified") p.trackOn else p.accent)
                if (fillState == "failed") {
                    val manual = fill.optJSONArray("manualApns")
                    if (manual != null && manual.length() > 0) {
                        Spacer(Modifier.height(8.dp))
                        SoftButton(p, stringResource(R.string.carrier_fill_apn_copy),
                            null, Modifier.fillMaxWidth()) {
                            val sb = StringBuilder()
                            for (i in 0 until manual.length()) {
                                val m = manual.optJSONObject(i) ?: continue
                                sb.append("Name: ").append(m.optString("name"))
                                    .append("\nAPN: ").append(m.optString("apn"))
                                    .append("\nType: ").append(m.optString("type"))
                                    .append("\nMCC: ").append(m.optString("mcc"))
                                    .append("\nMNC: ").append(m.optString("mnc"))
                                    .append("\n\n")
                            }
                            a.copyManualApn(sb.toString().trim())
                        }
                        Spacer(Modifier.height(8.dp))
                        SoftButton(p, stringResource(R.string.carrier_fill_apn_open),
                            null, Modifier.fillMaxWidth()) { a.openApnSettings() }
                    }
                }
                if (fillState == "observing" || fillState == "verified"
                    || fillState == "rolledback" || fillState == "failed") {
                    Spacer(Modifier.height(8.dp))
                    SoftButton(p, stringResource(R.string.carrier_fill_undo), null,
                        Modifier.fillMaxWidth()) { a.undoCarrierFill(o.toString()) }
                }
            }
        }
    }

    private fun featureIcon(id: String): ImageVector = when (id) {
        "volte", "vonr" -> Icons.Filled.Phone
        "vowifi" -> AppIcons.Wifi
        "vilte" -> AppIcons.Videocam
        "ut" -> AppIcons.SettingsPhone
        "crossSimCarrier" -> AppIcons.SimCard
        "wfcRoamingCarrier" -> AppIcons.Public
        "ussdIms" -> AppIcons.Dialpad
        "nrSa", "nrSignalBars" -> AppIcons.SignalCellularAlt
        "ltePlus" -> AppIcons.SignalCellularAlt
        "apnEdit" -> AppIcons.Router
        "tiktokFix" -> AppIcons.MusicNote
        else -> AppIcons.Tune
    }

    // ---- log / tabs / sheets ----

    @Composable
    private fun LogPage(a: MainActivity, s: UiState, p: Pal) {
        val lines = remember(s.log) { if (s.log.isEmpty()) emptyList() else s.log.lines() }
        val state = rememberLazyListState()
        LaunchedEffect(lines.size) {
            if (lines.isNotEmpty()) state.animateScrollToItem(lines.size - 1)
        }
        Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 6.dp)) {
            GlassCard(p, Modifier.weight(1f)) {
                Text(stringResource(R.string.log_title), fontSize = 17.sp,
                    fontWeight = FontWeight.Bold, color = p.text)
                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.weight(1f, fill = false), state = state) {
                    itemsIndexed(lines) { _, line ->
                        Text(line, fontSize = 12.sp, color = p.sub,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(vertical = 2.dp))
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            SoftButton(p, stringResource(R.string.log_clear), Icons.Filled.Delete,
                Modifier.fillMaxWidth()) { a.clearLog() }
            Spacer(Modifier.height(6.dp))
        }
    }

    @Composable
    private fun TabBar(a: MainActivity, p: Pal, subs: List<JSONObject>, tab: Int, onTab: (Int) -> Unit) {
        val labels = listOf(stringResource(R.string.tab_home)) +
            subs.map { it.optString("name") } + listOf(stringResource(R.string.tab_log))
        val icons = listOf(Icons.Filled.Home) +
            subs.map { AppIcons.SimCard } + listOf(AppIcons.ListAlt)
        Box(Modifier.fillMaxWidth().navigationBarsPadding()
            .padding(horizontal = 18.dp).padding(top = 6.dp, bottom = 12.dp)) {
            Row(
                Modifier.fillMaxWidth().shadow(12.dp, RoundedCornerShape(50))
                    .clip(RoundedCornerShape(50))
                    .background(p.card.copy(alpha = 0.92f))
                    .border(1.dp, Color.White.copy(alpha = 0.5f), RoundedCornerShape(50))
                    .padding(6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                labels.forEachIndexed { i, label ->
                    val selected = i == tab
                    val bg by animateColorAsState(
                        if (selected) p.accent else Color.Transparent, tween(220), label = "tab")
                    Pressable(Modifier.weight(1f), onClick = { onTab(i) }) {
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(50)).background(bg)
                                .padding(horizontal = 4.dp, vertical = 7.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(icons[i], null, Modifier.size(21.dp),
                                tint = if (selected) Color.White else p.sub)
                            Text(label, fontSize = 12.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                color = if (selected) Color.White else p.sub)
                        }
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Sheet(p: Pal, title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            containerColor = p.card.copy(alpha = 0.97f),
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)
                .padding(bottom = 20.dp)) {
                Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = p.text,
                    modifier = Modifier.align(Alignment.CenterHorizontally))
                Spacer(Modifier.height(10.dp))
                content()
            }
        }
    }

    @Composable
    private fun TileGrid(
        p: Pal, items: List<TileItem>, onPick: (Int) -> Unit
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items.chunked(2).forEachIndexed { row, rowItems ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    rowItems.forEachIndexed { col, item ->
                        val (title, sub, selected) = item
                        val idx = row * 2 + col
                        PillEntrance(idx, Modifier.weight(1f)) {
                        Pressable(Modifier.fillMaxWidth(), onClick = { onPick(idx) }) {
                            Column(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(50))
                                    .background(if (selected) p.row else p.bg.copy(alpha = 0.6f))
                                    .padding(horizontal = 18.dp, vertical = 10.dp)
                            ) {
                                Text(title, fontSize = 15.sp, color = p.text, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                                Spacer(Modifier.height(3.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(sub, fontSize = 12.sp,
                                        color = item.subColor ?: p.sub,
                                        fontWeight = if (item.subColor != null)
                                            FontWeight.Bold else FontWeight.Normal,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (selected) Icon(Icons.Filled.Check, null,
                                        Modifier.size(18.dp), tint = p.accent)
                                }
                            }
                        }
                        }
                    }
                    if (rowItems.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }

    @Composable
    private fun ThemeSheet(a: MainActivity, p: Pal, onDismiss: () -> Unit) {
        val ids = a.themeIds(); val names = a.themeNames()
        Sheet(p, stringResource(R.string.theme), onDismiss) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ids.indices.chunked(2).forEach { rowIdx ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        rowIdx.forEach { i ->
                            val selected = ids[i] == a.themeId()
                            PillEntrance(i, Modifier.weight(1f)) {
                            Pressable(Modifier.fillMaxWidth(),
                                onClick = { a.selectTheme(ids[i]); onDismiss() }) {
                                Column(
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(50))
                                        .background(if (selected) p.row else p.bg.copy(alpha = 0.6f))
                                        .padding(horizontal = 18.dp, vertical = 10.dp)
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        a.themeSwatches(i).forEach { c ->
                                            Box(Modifier.size(22.dp).clip(CircleShape)
                                                .background(Color(c)))
                                        }
                                    }
                                    Spacer(Modifier.height(6.dp))
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(names[i], fontSize = 15.sp, color = p.text,
                                            fontWeight = if (selected) FontWeight.Bold
                                            else FontWeight.Normal,
                                            modifier = Modifier.weight(1f))
                                        if (selected) Icon(Icons.Filled.Check, null,
                                            Modifier.size(18.dp), tint = p.accent)
                                    }
                                }
                            }
                            }
                        }
                        if (rowIdx.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }

    @Composable
    private fun LanguageSheet(a: MainActivity, p: Pal, onDismiss: () -> Unit) {
        val cur = a.languageTag()
        val items = listOf(
            TileItem(stringResource(R.string.language_system), "", cur.isEmpty()),
            TileItem("English", "en", cur.startsWith("en")),
            TileItem("中文", "zh-CN", cur.startsWith("zh"))
        )
        Sheet(p, stringResource(R.string.language), onDismiss) {
            TileGrid(p, items) { i -> a.setLanguageTag(items[i].sub); onDismiss() }
        }
    }

    @Composable
    private fun CountrySheet(a: MainActivity, p: Pal, onDismiss: () -> Unit) {
        val countries = a.tiktokCountries(); val flags = a.tiktokFlags()
        val items = countries.indices.map { i ->
            TileItem("${flags[i]} ${countries[i][1]}", countries[i][0].uppercase(),
                countries[i][0] == a.tiktokCountryCode())
        }
        Sheet(p, stringResource(R.string.tiktok_country), onDismiss) {
            TileGrid(p, items) { i -> a.selectCountry(countries[i][0]); onDismiss() }
        }
    }

    @Composable
    private fun CaptiveSheet(a: MainActivity, s: UiState, p: Pal, current: String,
                             onDismiss: () -> Unit) {
        val latMap = remember(s.latency) {
            (s.latency?.lines() ?: emptyList()).mapNotNull { line ->
                val parts = line.split("\t")
                if (parts.size >= 2) parts[0] to parts[1] else null
            }.toMap()
        }
        fun msOf(v: String?) = v?.substringBefore(" ")?.toIntOrNull()
        val ranked = latMap.values.mapNotNull { msOf(it) }.sorted()
        fun latColor(ms: Int?): Color? {
            if (ms == null || ranked.isEmpty()) return null
            val t = if (ranked.size == 1) 0f
                else ranked.indexOf(ms).toFloat() / (ranked.size - 1)
            // Fastest green -> yellow -> orange -> slowest red.
            return when {
                t < 0.5f -> lerp(Color(0xFF1FA463), Color(0xFFE3B505), t * 2f)
                else -> lerp(Color(0xFFE3B505), Color(0xFFD64541), (t - 0.5f) * 2f)
            }
        }
        val fastest = latMap.entries.minByOrNull { msOf(it.value) ?: Int.MAX_VALUE }?.key
        val items = CaptivePresets.IDS.indices.map { i ->
            val name = CaptivePresets.NAMES[i]
            val lat = latMap[name]
            TileItem(
                if (name == fastest) "⚡ $name" else name,
                lat ?: "—",
                CaptivePresets.IDS[i] == current,
                if (lat != null && msOf(lat) == null) Color(0xFFD64541)
                else latColor(msOf(lat)))
        }
        Sheet(p, stringResource(R.string.captive_portal_fix), onDismiss) {
            if (s.latencyRunning) {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = p.trackOn)
                Spacer(Modifier.height(10.dp))
            }
            TileGrid(p, items) { i -> a.selectCaptive(CaptivePresets.IDS[i]); onDismiss() }
            Spacer(Modifier.height(10.dp))
            SoftButton(p,
                if (s.latencyRunning) stringResource(R.string.captive_latency_testing)
                else stringResource(R.string.captive_latency_test),
                AppIcons.Speed, Modifier.fillMaxWidth()) {
                if (!s.latencyRunning) a.testCaptiveLatency()
            }
        }
    }
}
