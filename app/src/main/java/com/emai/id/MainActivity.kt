package com.emai.id

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.*
import kotlin.math.roundToInt

val Bg0 = Color(0xFF171423); val Panel0 = Color(0xFF211C33)
val Cell0 = Color(0xFF292141); val Txt0 = Color(0xFFECE9F7)
val Muted0 = Color(0xFFA79FC4); val Accent0 = Color(0xFFB7A6FF)
var Bg by mutableStateOf(Bg0); var Panel by mutableStateOf(Panel0)
var Cell by mutableStateOf(Cell0); var Txt by mutableStateOf(Txt0)
var Muted by mutableStateOf(Muted0); var AccentCur by mutableStateOf(Accent0)
/** Baris hasil pencarian belum/sudah dipakai registrasi. */
data class UsageHeader(val text: String, val key: String,
                       val section: String? = null)
data class UsageAcc(val acc: Account, val info: String,
                    val used: Boolean, val failed: Boolean = false)
/** Grid pil akun 2 kolom biar daftar akun ngga numpuk scroll panjang. */
data class UsageGrid(val rows: List<UsageAcc>, val key: String)

/** Angka badge pas di tengah lingkaran: buang font padding + pangkas line height. */
val BadgeTextStyle = TextStyle(
    textAlign = TextAlign.Center,
    platformStyle = PlatformTextStyle(includeFontPadding = false),
    lineHeightStyle = LineHeightStyle(
        alignment = LineHeightStyle.Alignment.Center,
        trim = LineHeightStyle.Trim.Both
    )
)
/** Saklar Tema warna dinamis: hidup = aksen+surface Material You sistem,
 *  mati = palet lavender bawaan. Mengubah state palet global -> recompose. */
fun applyDynamic(ctx: Context, on: Boolean): Color {
    if (on && Build.VERSION.SDK_INT >= 31) {
        val sc = dynamicDarkColorScheme(ctx)
        // Panel kedua cuma sedikit lebih terang dari background (adem Salt),
        // BUKAN surfaceVariant/secondaryContainer Material You yang abu terang.
        Bg = sc.background
        AccentCur = sc.primary
        Panel = androidx.compose.ui.graphics.lerp(Bg, AccentCur, 0.07f)
        Cell = androidx.compose.ui.graphics.lerp(Bg, AccentCur, 0.13f)
        Txt = sc.onSurface; Muted = sc.onSurfaceVariant
    } else {
        Bg = Bg0; Panel = Panel0; Cell = Cell0; Txt = Txt0; Muted = Muted0
        AccentCur = Accent0
    }
    return AccentCur
}
val FieldShape = RoundedCornerShape(16.dp)
/** URL di isi email jadi link bisa diklik (buka browser), warna aksen/dynamic + garis bawah. */
private val UrlRegex = Regex("""(?i)\b(?:https?://|www\.)[^\s<>"'\[\]{}|\\^`]+""")
fun linkifyBody(text: String, accent: Color): AnnotatedString = buildAnnotatedString {
    var last = 0
    for (m in UrlRegex.findAll(text)) {
        var url = m.value
        // Buang tanda baca penutup kalimat yang bukan bagian URL.
        while (url.isNotEmpty() && url.last() in ".,;:!?") url = url.dropLast(1)
        while (url.endsWith(")") && url.count { it == '(' } < url.count { it == ')' })
            url = url.dropLast(1)
        if (url.isEmpty()) continue
        val start = m.range.first
        if (start > last) append(text.substring(last, start))
        val href = if (url.startsWith("www.", true)) "https://$url" else url
        withLink(LinkAnnotation.Url(href, TextLinkStyles(
            SpanStyle(color = accent, textDecoration = TextDecoration.Underline)))) {
            append(url)
        }
        last = start + url.length
    }
    if (last < text.length) append(text.substring(last))
}
/** Font Neue Einstellung sama Youai. Hierarki: judul Bold/SemiBold,
 *  isi Regular, label Medium, teks redup Regular. */
val NeueEinstellung = FontFamily(
    Font(R.font.neue_einstellung_regular, FontWeight.Normal),
    Font(R.font.neue_einstellung_medium, FontWeight.Medium),
    Font(R.font.neue_einstellung_semibold, FontWeight.SemiBold),
    Font(R.font.neue_einstellung_bold, FontWeight.Bold),
)
val EmAiTypography = Typography(
    displayLarge = Typography().displayLarge.copy(fontFamily = NeueEinstellung, fontWeight = FontWeight.Bold),
    displayMedium = Typography().displayMedium.copy(fontFamily = NeueEinstellung, fontWeight = FontWeight.Bold),
    headlineLarge = Typography().headlineLarge.copy(fontFamily = NeueEinstellung, fontWeight = FontWeight.Bold),
    headlineMedium = Typography().headlineMedium.copy(fontFamily = NeueEinstellung, fontWeight = FontWeight.SemiBold),
    headlineSmall = Typography().headlineSmall.copy(fontFamily = NeueEinstellung, fontWeight = FontWeight.SemiBold),
    titleLarge = Typography().titleLarge.copy(fontFamily = NeueEinstellung, fontWeight = FontWeight.SemiBold),
    titleMedium = Typography().titleMedium.copy(fontFamily = NeueEinstellung, fontWeight = FontWeight.SemiBold),
    titleSmall = Typography().titleSmall.copy(fontFamily = NeueEinstellung, fontWeight = FontWeight.Medium),
    bodyLarge = Typography().bodyLarge.copy(fontFamily = NeueEinstellung, fontWeight = FontWeight.Normal),
    bodyMedium = Typography().bodyMedium.copy(fontFamily = NeueEinstellung, fontWeight = FontWeight.Normal),
    bodySmall = Typography().bodySmall.copy(fontFamily = NeueEinstellung, fontWeight = FontWeight.Normal),
    labelLarge = Typography().labelLarge.copy(fontFamily = NeueEinstellung, fontWeight = FontWeight.Medium),
    labelMedium = Typography().labelMedium.copy(fontFamily = NeueEinstellung, fontWeight = FontWeight.Medium),
    labelSmall = Typography().labelSmall.copy(fontFamily = NeueEinstellung, fontWeight = FontWeight.Medium),
)
@Composable
fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = AccentCur, unfocusedBorderColor = Muted.copy(alpha = 0.55f),
    focusedLabelColor = AccentCur, unfocusedLabelColor = Muted,
    cursorColor = AccentCur, focusedTextColor = Txt, unfocusedTextColor = Txt)

class MainActivity : FragmentActivity() {
    val oauthCode = mutableStateOf<String?>(null)
    val oauthError = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleOAuthIntent(intent)
        setContent {
            MaterialTheme(typography = EmAiTypography, colorScheme = darkColorScheme(
                primary = Accent0, onPrimary = Bg0, background = Bg0,
                surface = Panel0, onSurface = Txt0,
                surfaceVariant = Panel0, onSurfaceVariant = Muted0,
                secondaryContainer = Cell0, onSecondaryContainer = Txt0,
            )) { EmAiApp(this@MainActivity) }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOAuthIntent(intent)
    }

    private fun handleOAuthIntent(intent: android.content.Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme == "com.emai.id" && uri.path == "/oauth2redirect") {
            oauthCode.value = uri.getQueryParameter("code")
            oauthError.value = uri.getQueryParameter("error")
        }
    }
}

fun vibrate(ctx: Context) {
    val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
    if (Build.VERSION.SDK_INT >= 26)
        v.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
    else @Suppress("DEPRECATION") v.vibrate(40)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun EmAiApp(activity: MainActivity) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var dynamic by remember { mutableStateOf(Store.setting(ctx, "dynamic", true)) }
    val accent = remember(dynamic) { applyDynamic(ctx, dynamic) }
    // Status bar + navigation bar persis warna background app (dynamic ikut),
    // edge-to-edge mulus ngga kelihatan terpotong.
    SideEffect {
        val w = activity.window
        @Suppress("DEPRECATION")
        w.statusBarColor = Bg.toArgb()
        @Suppress("DEPRECATION")
        w.navigationBarColor = Bg.toArgb()
        if (Build.VERSION.SDK_INT >= 29) {
            w.isStatusBarContrastEnforced = false
            w.isNavigationBarContrastEnforced = false
        }
        androidx.core.view.WindowCompat.getInsetsController(w, w.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }
    var notif by remember { mutableStateOf(Store.setting(ctx, "notif", true)) }
    var realtime by remember { mutableStateOf(Store.setting(ctx, "realtime", true)) }
    var bubble by remember { mutableStateOf(Store.setting(ctx, "bubble", false)) }
    var accCols by remember { mutableStateOf(
        ctx.getSharedPreferences("emai_settings", Context.MODE_PRIVATE)
            .getInt("acc_cols", 4).coerceIn(2, 6)) }
    // Indikator realtime: 0 abu (mati), 1 merah (putus/nyambung), 2 hijau (aktif)
    var rtState by remember { mutableStateOf(0) }
    LaunchedEffect(notif, realtime) {
        while (true) {
            rtState = when {
                !notif || !realtime -> 0
                MailWatchService.connectedAccounts > 0 -> 2
                else -> 1
            }
            delay(1000)
        }
    }
    val notifPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()) { }
    // Pertama buka app minta izin semua berurutan sekali:
    // notifikasi -> overlay (bubble) -> baterai/latar.
    // Langkah disimpan, lanjut tiap balik ke app (ON_RESUME),
    // sesudah selesai tidak ditanya lagi.
    val permPrefs = remember {
        ctx.getSharedPreferences("emai_settings", Context.MODE_PRIVATE)
    }
    var permBusyAt by remember { mutableStateOf(0L) }
    fun advancePerm() {
        val now = System.currentTimeMillis()
        if (now - permBusyAt < 1500) return
        var step = permPrefs.getInt("perm_step", 0)
        while (step < 3) {
            val missing = when (step) {
                0 -> Build.VERSION.SDK_INT >= 33 &&
                    ctx.checkSelfPermission(
                        android.Manifest.permission.POST_NOTIFICATIONS) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                1 -> !android.provider.Settings.canDrawOverlays(ctx)
                else -> !(ctx.getSystemService(Context.POWER_SERVICE)
                    as android.os.PowerManager)
                    .isIgnoringBatteryOptimizations(ctx.packageName)
            }
            step++
            permPrefs.edit().putInt("perm_step", step).apply()
            if (!missing) continue
            permBusyAt = now
            when (step - 1) {
                0 -> notifPerm.launch(
                    android.Manifest.permission.POST_NOTIFICATIONS)
                1 -> runCatching {
                    ctx.startActivity(Intent(
                        android.provider.Settings
                            .ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:${ctx.packageName}")))
                }
                else -> runCatching {
                    ctx.startActivity(Intent(
                        android.provider.Settings
                            .ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        android.net.Uri.parse("package:${ctx.packageName}")))
                }.onFailure {
                    runCatching {
                        ctx.startActivity(Intent(
                            android.provider.Settings
                                .ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }
                }
            }
            return
        }
    }
    LaunchedEffect(Unit) {
        if (notif) MailNotif.schedule(ctx); AutoBackup.schedule(ctx)
        PushWake.refreshToken(ctx)
        delay(600); advancePerm()
    }

    var accounts by remember { mutableStateOf(Store.loadAccounts(ctx)) }
    var activeId by remember { mutableStateOf(Store.activeId(ctx)) }
    val active = accounts.firstOrNull { it.id == activeId } ?: accounts.firstOrNull()

    var folder by remember { mutableStateOf("Inbox") }
    var swipeTitle by remember { mutableStateOf<String?>(null) }
    var msgs by remember { mutableStateOf<List<Msg>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var syncLimit by remember { mutableStateOf(10) }
    var error by remember { mutableStateOf<String?>(null) }
    var search by remember { mutableStateOf("") }
    var searchOpen by remember { mutableStateOf(false) }

    var drawerOpen by remember { mutableStateOf(false) }
    var sheetOpen by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var compose by remember { mutableStateOf<Triple<String, String, String>?>(null) }
    var ctxMsg by remember { mutableStateOf<Msg?>(null) }
    var ctxAcc by remember { mutableStateOf<Account?>(null) }
    var addOpen by remember { mutableStateOf(false) }
    var editAcc by remember { mutableStateOf<Account?>(null) }
    var selMode by remember { mutableStateOf(false) }
    var checked by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var undoMsg by remember { mutableStateOf<Msg?>(null) }
    var toast by remember { mutableStateOf<String?>(null) }
    var reading by remember { mutableStateOf<Msg?>(null) }
    var readingBody by remember { mutableStateOf<String?>(null) }
    var readingAtt by remember { mutableStateOf<List<Attachment>>(emptyList()) }
    var unreadMap by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var searchResults by remember { mutableStateOf<List<Msg>?>(null) }
    var expandedCats by remember { mutableStateOf<Set<String>>(emptySet()) }
    // Cek belum/sudah dipakai registrasi: accId -> jumlah email cocok
    // pengirim/subjek di Inbox akun itu, null = gagal cek.
    var usageMap by remember { mutableStateOf<Map<String, Int?>>(emptyMap()) }
    var usageChecking by remember { mutableStateOf(false) }
    var usedMarks by remember { mutableStateOf(Store.usedMarks(ctx)) }
    // Belum dipakai default kebuka (grid pil 2 kolom, yang pertama
    // disorot siap salin) biar langsung ketemu tanpa cek satu-satu.
    // Sudah/gagal default tertutup, cuma header + jumlah, ketuk buat buka.
    var expandedUsage by remember { mutableStateOf(setOf("belum")) }
    var backupStatus by remember { mutableStateOf(AutoBackup.lastStatus(ctx)) }
    var pickBackupMode by remember { mutableStateOf<String?>(null) }
    var pickDriveBackupIds by remember { mutableStateOf<Set<String>?>(null) }
    var pickDriveRestore by remember { mutableStateOf(false) }
    // Restore Drive tanpa akun login (mis. habis hapus data): login Google
    // dulu buat pilih akun Drive sumber, habis itu ambil backup-nya.
    var pendingDriveRestore by remember {
        mutableStateOf(ctx.getSharedPreferences("emai_settings", Context.MODE_PRIVATE)
            .getBoolean("pending_drive_restore", false))
    }
    fun setPendingDriveRestore(v: Boolean) {
        pendingDriveRestore = v
        ctx.getSharedPreferences("emai_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("pending_drive_restore", v).apply()
    }
    var pickRestoreText by remember { mutableStateOf<String?>(null) }
    var pendingExportIds by remember { mutableStateOf<Set<String>?>(null) }
    val clipboard = LocalClipboardManager.current

    fun refresh(target: Account? = active, targetFolder: String = folder,
                limit: Int = syncLimit, keepShown: Boolean = false) {
        val acc = target ?: run { msgs = emptyList(); return }
        if (!keepShown) msgs = Store.cachedMsgs(ctx, acc.id, targetFolder)
            .newestFirst().take(limit)
        loading = true; error = null
        scope.launch {
            try {
                // Batas sinkron: hanya email terbaru (limit terakhir), terbaru di atas
                val fresh = withContext(Dispatchers.IO) {
                    ImapClient(acc).fetch(targetFolder, limit)
                }.newestFirst()
                // Jangan timpa tampilan bila akun/folder sudah berganti
                if (Store.activeId(ctx) == acc.id && folder == targetFolder) msgs = fresh
                Store.cacheMsgs(ctx, acc.id, targetFolder, fresh)
            } catch (e: Exception) {
                if (Store.activeId(ctx) == acc.id && folder == targetFolder)
                    error = e.message ?: "Gagal memuat"
            } finally { loading = false }
        }
    }
    // Sinkron otomatis: app dibuka, akun/folder berganti (balik ke 10 terbaru)
    LaunchedEffect(active?.id, folder) { syncLimit = 10; refresh(limit = 10) }
    // Sinkron otomatis tiap app kembali ke depan (ON_RESUME)
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, active?.id, folder) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) { refresh(); advancePerm() }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    LaunchedEffect(search, folder, active?.id) {
        if (search.isBlank()) { searchResults = null; return@LaunchedEffect }
        delay(600)
        val acc = active ?: return@LaunchedEffect
        searchResults = try {
            withContext(Dispatchers.IO) { ImapClient(acc).search(folder, search) }
        } catch (_: Exception) { null }
    }
    // Cek semua akun paralel: akun mana yang sudah ada email dari layanan
    // yang dicari (sudah dipakai registrasi) dan mana yang masih bersih.
    LaunchedEffect(search, accounts.joinToString(",") { it.id }) {
        if (search.isBlank()) {
            usageMap = emptyMap(); usageChecking = false; return@LaunchedEffect
        }
        delay(800)
        usageChecking = true; usageMap = emptyMap()
        val q = search.trim()
        usageMap = coroutineScope {
            accounts.map { a ->
                async(Dispatchers.IO) {
                    a.id to runCatching {
                        ImapClient(a).searchCount("Inbox", q)
                    }.getOrNull()
                }
            }.awaitAll().toMap()
        }
        usageChecking = false
    }
    LaunchedEffect(msgs, folder, active?.id) {
        val acc = active ?: return@LaunchedEffect
        if (folder == "Inbox" && msgs.isNotEmpty()) {
            unreadMap = unreadMap + (acc.id to msgs.count { !it.seen })
            Store.cacheMsgs(ctx, acc.id, folder, msgs)
        }
    }
    LaunchedEffect(sheetOpen) {
        if (!sheetOpen) return@LaunchedEffect
        unreadMap = accounts.associate { a ->
            a.id to Store.cachedMsgs(ctx, a.id, "Inbox").count { !it.seen }
        }
        accounts.forEach { a ->
            scope.launch {
                runCatching {
                    val fresh = withContext(Dispatchers.IO) { ImapClient(a).fetch("Inbox") }
                    Store.cacheMsgs(ctx, a.id, "Inbox", fresh)
                    unreadMap = unreadMap + (a.id to fresh.count { !it.seen })
                }
            }
        }
    }
    LaunchedEffect(toast) { if (toast != null) { delay(2500); toast = null } }
    var handledOAuthCode by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(activity.oauthCode.value, activity.oauthError.value) {
        val code = activity.oauthCode.value
        val oerr = activity.oauthError.value
        if (oerr != null) {
            toast = "Login Google dibatalkan/gagal: $oerr"
            setPendingDriveRestore(false)
            activity.oauthError.value = null
        } else if (code != null && code != handledOAuthCode) {
            // JANGAN null-kan oauthCode di sini: key LaunchedEffect berubah ->
            // coroutine tukar token ke-cancel sebelum akun tersimpan.
            handledOAuthCode = code
            try {
                val acc = withContext(Dispatchers.IO) {
                    val (email, refresh, _) = GoogleOAuth.exchange(ctx, code)
                    Account(
                        id = System.currentTimeMillis().toString(),
                        name = email.substringBefore("@"), email = email, pass = "",
                        refreshToken = refresh,
                    )
                }
                // Simpan + aktifkan DULU, baru sinkron. Akun tidak hilang
                // walau tes/sinkron IMAP gagal.
                accounts = (accounts.filter {
                            !it.email.equals(acc.email, true) } + acc).toMutableList()
                Store.saveAccounts(ctx, accounts)
                activeId = acc.id; Store.setActiveId(ctx, acc.id)
                addOpen = false; sheetOpen = false; drawerOpen = false
                folder = "Inbox"
                if (pendingDriveRestore) {
                    setPendingDriveRestore(false)
                    toast = "Ambil backup Drive ${acc.email}…"
                    val text = withContext(Dispatchers.IO) {
                        runCatching { AutoBackup.driveText(ctx, acc.id) }.getOrNull()
                    }
                    if (text != null) pickRestoreText = text
                    else toast = "Belum ada backup di Drive ${acc.email}"
                } else {
                    toast = "Akun Google tersambung, sinkron…"
                }
                refresh(acc, "Inbox", limit = 10)
            } catch (e: Exception) {
                toast = "Login Google gagal: ${e.message}"
            } finally {
                activity.oauthCode.value = null
            }
        }
    }

    fun imapAction(uids: List<Long>, action: String, after: () -> Unit = {}) {
        val acc = active ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) { ImapClient(acc).action(folder, uids, action) }
                after()
            } catch (e: Exception) { toast = e.message; refresh() }
        }
    }


    // Buka isi email: akun diambil segar dari Store (token hasil restore),
    // bukan objek akun lama di state. Gagal/kosong tampil jelas + bisa coba lagi,
    // jangan spinner diam.
    fun openMsg(m: Msg) {
        msgs = msgs.map { if (it.uid == m.uid) it.copy(seen = true) else it }
        if (!m.seen) imapAction(listOf(m.uid), "seen")
        reading = m; readingBody = null; readingAtt = emptyList()
        val acc = Store.loadAccounts(ctx)
            .firstOrNull { it.id == Store.activeId(ctx) } ?: active
        if (acc == null) {
            readingBody = "Gagal memuat isi: akun belum tersambung"
            return
        }
        val targetFolder = folder
        scope.launch {
            val body = try {
                withContext(Dispatchers.IO) {
                    ImapClient(acc).fetchBody(targetFolder, m.uid)
                }
            } catch (e: Exception) {
                "Gagal memuat isi: ${e.message}"
            }
            if (reading?.uid == m.uid)
                readingBody = body.ifBlank {
                    "Gagal memuat isi: email kosong dari server"
                }
            if (m.hasAttach) {
                val atts = try {
                    withContext(Dispatchers.IO) {
                        ImapClient(acc).fetchAttachments(targetFolder, m.uid)
                    }
                } catch (_: Exception) { emptyList() }
                if (reading?.uid == m.uid) readingAtt = atts
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) toast = if (Backup.exportTo(ctx, uri, pendingExportIds)) "Backup tersimpan" else "Backup gagal"
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val text = runCatching {
                ctx.contentResolver.openInputStream(uri)?.use {
                    it.readBytes().toString(Charsets.UTF_8)
                }
            }.getOrNull()
            if (text != null && Backup.accountsIn(text).isNotEmpty())
                pickRestoreText = text
            else toast = "Restore gagal: file tidak dikenal"
        }
    }

    MaterialTheme(typography = EmAiTypography, colorScheme = darkColorScheme(primary = accent, background = Bg, surface = Panel)) {
        Box(Modifier.fillMaxSize().background(Bg).windowInsetsPadding(WindowInsets.systemBars)) {
            if (reading != null) {
                val m = reading!!
                Column(Modifier.fillMaxSize().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Kembali", tint = Txt,
                            modifier = Modifier.size(22.dp).clickable { reading = null })
                        // Tekan lama buat pilih + salin teks sebagian (Bos)
                        SelectionContainer(Modifier.weight(1f)) {
                            Text(m.subject, color = Txt, fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    SelectionContainer {
                        Column {
                            Text(m.from, color = Muted, fontSize = 13.sp)
                            Text(m.date, color = Muted, fontSize = 12.sp)
                        }
                    }
                    HorizontalDivider(color = Panel)
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (readingBody == null) {
                            CircularProgressIndicator(color = accent)
                        } else {
                            extractOtp(m.subject, readingBody!!)?.let { code ->
                                Button(onClick = {
                                    clipboard.setText(AnnotatedString(code))
                                    toast = "Kode $code tersalin"
                                }, colors = ButtonDefaults.buttonColors(
                                    containerColor = accent, contentColor = Bg),
                                    modifier = Modifier.fillMaxWidth()) {
                                    Text("Salin kode $code", fontWeight = FontWeight.Bold)
                                }
                            }
                            SelectionContainer {
                                Text(linkifyBody(readingBody!!, accent),
                                    color = Txt, fontSize = 14.sp)
                            }
                            if (readingBody!!.startsWith("Gagal memuat isi")) {
                                Button(onClick = { openMsg(m) },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = accent, contentColor = Bg),
                                    modifier = Modifier.fillMaxWidth()) {
                                    Text("Coba lagi", fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                        readingAtt.forEach { a ->
                            Row(Modifier.fillMaxWidth().clip(FieldShape).background(Cell)
                                .clickable {
                                    if (!openAttachment(ctx, a))
                                        toast = "Tidak ada app buat buka ${a.name}"
                                }.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Icon(Icons.Filled.AttachFile, null, tint = accent,
                                    modifier = Modifier.size(20.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(a.name, color = Txt, fontSize = 13.sp,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${a.bytes.size / 1024} KB — klik buat buka",
                                        color = Muted, fontSize = 11.sp)
                                }
                                Icon(Icons.Filled.Download, "Unduh", tint = accent,
                                    modifier = Modifier.size(22.dp).clickable {
                                        toast = if (downloadAttachment(ctx, a))
                                            "Terunduh ke Download" else "Gagal unduh"
                                    })
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            compose = Triple(replyAllTo(m, active?.email ?: ""),
                                if (m.subject.startsWith("Re:")) m.subject else "Re: ${m.subject}",
                                "\n\n--- ${m.from} ---\n" + (readingBody ?: ""))
                            reading = null
                        }, colors = ButtonDefaults.buttonColors(
                            containerColor = accent, contentColor = Bg),
                            modifier = Modifier.weight(1f)) { Text("Balas") }
                        Button(onClick = {
                            compose = Triple("", "Fwd: ${m.subject}",
                                "\n\n--- ${m.from} ---\n" + (readingBody ?: ""))
                            reading = null
                        }, colors = ButtonDefaults.buttonColors(
                            containerColor = Cell, contentColor = Txt),
                            modifier = Modifier.weight(1f)) { Text("Teruskan") }
                        Button(onClick = {
                            msgs = msgs.filter { it.uid != m.uid }
                            imapAction(listOf(m.uid), "delete"); reading = null
                        }, colors = ButtonDefaults.buttonColors(
                            containerColor = Cell, contentColor = Color(0xFFFF8A80)),
                            modifier = Modifier.weight(1f)) { Text("Hapus") }
                    }
                }
            } else if (settingsOpen) {
                SettingsScreen(
                    accent, dynamic, notif, realtime, bubble, accCols,
                    onBack = { settingsOpen = false },
                    onDynamic = { dynamic = it; Store.setSetting(ctx, "dynamic", it) },
                    onNotif = {
                        notif = it; Store.setSetting(ctx, "notif", it)
                        if (it) {
                            if (Build.VERSION.SDK_INT >= 33)
                                notifPerm.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                            MailNotif.schedule(ctx)
                        } else MailNotif.cancel(ctx)
                    },
                    onRealtime = {
                        realtime = it; Store.setSetting(ctx, "realtime", it)
                        if (notif) MailNotif.schedule(ctx)
                    },
                    onBubble = {
                        bubble = it; Store.setSetting(ctx, "bubble", it)
                        if (it && android.os.Build.VERSION.SDK_INT >= 23 &&
                            !android.provider.Settings.canDrawOverlays(ctx)) {
                            runCatching {
                                ctx.startActivity(android.content.Intent(
                                    android.provider.Settings
                                        .ACTION_MANAGE_OVERLAY_PERMISSION,
                                    android.net.Uri.parse("package:" + ctx.packageName)))
                            }
                        }
                        if (!it) OtpBubble.hide(ctx)
                    },
                    onAccCols = { accCols = it
                        ctx.getSharedPreferences("emai_settings", Context.MODE_PRIVATE)
                            .edit().putInt("acc_cols", it).apply() },
                    onBackup = { pickBackupMode = "file" },
                    onRestore = { importLauncher.launch(arrayOf("application/json", "*/*")) },
                    backupStatus = backupStatus,
                    onBackupNow = { pickBackupMode = "now" },
                    onRestoreLocal = {
                        val text = AutoBackup.localText(ctx)
                        if (text != null && Backup.accountsIn(text).isNotEmpty())
                            pickRestoreText = text
                        else toast = "Belum ada backup lokal di Download/EmAi"
                    },
                    onRestoreDrive = {
                        val hasDrive = accounts.any {
                            it.refreshToken.isNotBlank() ||
                                it.email.endsWith("@gmail.com", true) ||
                                it.email.endsWith("@googlemail.com", true)
                        }
                        if (hasDrive) pickDriveRestore = true
                        else {
                            setPendingDriveRestore(true)
                            toast = "Login Google buat pilih akun Drive…"
                            GoogleOAuth.start(ctx, "")
                        }
                    },
                )
            } else if (compose != null) {
                ComposeScreen(accent, compose!!,
                    onBack = { compose = null },
                    onDraft = { to, subj, body -> Store.saveDraft(ctx, to, subj, body) },
                    onSend = { to, subj, body, atts ->
                        val acc = active
                        if (acc == null) { toast = "Belum ada akun" }
                        else scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    smtpSend(acc, to, subj, body, atts)
                                }
                                Store.clearDraft(ctx)
                                toast = "Terkirim"; compose = null
                            } catch (e: Exception) { toast = e.message }
                        }
                    })
            } else {
                Column(Modifier.fillMaxSize()) {
                    // Header: judul folder, cari, titik tiga
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Text(
                            when {
                                selMode && checked.isNotEmpty() -> "Hapus ${checked.size} pesan"
                                selMode -> "Pilih pesan"
                                swipeTitle != null -> swipeTitle!!
                                else -> folder
                            },
                            color = Txt, fontSize = 19.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        if (loading) CircularProgressIndicator(
                            Modifier.size(18.dp), color = accent, strokeWidth = 2.dp)
                        // Realtime off: titik hilang sama sekali.
                        if (rtState != 0) Box(
                            Modifier.size(9.dp).clip(CircleShape).background(
                                if (rtState == 2) Color(0xFF4ADE80)
                                else Color(0xFFFF5252))
                        )
                        Icon(Icons.Filled.Search, "Cari", tint = accent,
                            modifier = Modifier.size(22.dp).clickable { searchOpen = !searchOpen })
                        Box {
                            Icon(Icons.Filled.MoreVert, "Menu", tint = accent,
                                modifier = Modifier.size(22.dp).clickable { menuOpen = true })
                            DropdownMenu(expanded = menuOpen,
                                onDismissRequest = { menuOpen = false },
                                shape = FieldShape,
                                containerColor = Panel) {
                                DropdownMenuItem(text = { Text("Pengaturan", color = Txt) },
                                    onClick = { menuOpen = false; settingsOpen = true })
                            }
                        }
                    }
                    if (searchOpen) {
                        OutlinedTextField(
                            search, { search = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            placeholder = { Text("Cari layanan / pengirim / subjek") }, singleLine = true,
                         shape = FieldShape, colors = fieldColors())
                        Spacer(Modifier.height(8.dp))
                    }
                    if (selMode) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
                                    .background(Panel).clickable {
                                        checked = msgs.map { it.uid }.toSet()
                                    }.padding(10.dp),
                                contentAlignment = Alignment.Center
                            ) { Text("Tandai semua", color = Txt, fontWeight = FontWeight.Bold, fontSize = 13.sp) }
                            Box(
                                Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
                                    .background(accent).clickable {
                                        val uids = checked.toList()
                                        msgs = msgs.filter { it.uid !in checked }
                                        selMode = false; checked = emptySet()
                                        imapAction(uids, "delete")
                                    }.padding(10.dp),
                                contentAlignment = Alignment.Center
                            ) { Text("Hapus", color = Bg, fontWeight = FontWeight.Bold, fontSize = 13.sp) }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    val pullState = rememberPullToRefreshState()
                    PullToRefreshBox(
                        isRefreshing = loading, onRefresh = { syncLimit = 10; refresh(limit = 10) },
                        state = pullState, modifier = Modifier.weight(1f),
                        indicator = {
                            PullToRefreshDefaults.Indicator(
                                state = pullState, isRefreshing = loading,
                                color = accent, containerColor = Panel,
                                modifier = Modifier.align(Alignment.TopCenter))
                        }
                    ) {
                        val shown = ((if (search.isBlank()) msgs else searchResults)
                            ?: msgs.filter {
                                it.from.contains(search, true) ||
                                    it.subject.contains(search, true)
                            }).newestFirst()
                        if (active == null) {
                            Column(
                                Modifier.fillMaxSize().padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Icon(Icons.Filled.Email, null, tint = Muted.copy(alpha = 0.45f),
                                    modifier = Modifier.size(84.dp))
                                Spacer(Modifier.height(16.dp))
                                Text("Belum ada akun", color = Txt, fontSize = 17.sp,
                                    fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(16.dp))
                                Button(onClick = { addOpen = true },
                                    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Bg)
                                ) { Text("+ Tambah akun") }
                            }
                        } else if (shown.isEmpty() && !loading && search.isBlank()) {
                            Column(
                                Modifier.fillMaxSize().padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Icon(Icons.Filled.Email, null, tint = Muted.copy(alpha = 0.45f),
                                    modifier = Modifier.size(84.dp))
                                Spacer(Modifier.height(16.dp))
                                Text(error ?: "Tidak ada pesan", color = Muted, fontSize = 14.sp)
                                Spacer(Modifier.height(12.dp))
                                Button(onClick = { refresh() },
                                    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Bg)
                                ) { Text("Coba lagi") }
                            }
                        } else {
                            val listState = rememberLazyListState()
                            LaunchedEffect(listState, shown.size, syncLimit, loading) {
                                snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index }
                                    .collect { last ->
                                        if (last != null && shown.isNotEmpty() &&
                                            last >= shown.size - 5 && shown.size >= syncLimit &&
                                            !loading && search.isBlank()) {
                                            syncLimit += 10
                                            refresh(limit = syncLimit, keepShown = true)
                                        }
                                    }
                            }
                            // Pencarian berkategori pengirim: header ringkas
                            // "Nama (N kata cocok)", ketuk buat buka/tutup,
                            // list ngga langsung panjang melebar.
                            val grouped: List<Map.Entry<String, List<Msg>>> =
                                if (search.isBlank()) emptyList()
                                else shown.groupBy { extractEmail(it.from).lowercase().ifBlank { "(tanpa pengirim)" } }
                                    .entries.sortedByDescending { it.value.size }
                            val display: List<Any> = if (search.isBlank()) shown else {
                                val out = mutableListOf<Any>()
                                // Belum/sudah dipakai registrasi layanan yang
                                // dicari, dicek ke Inbox semua akun. Akun yang
                                // belum selesai dicek tidak diklaim bersih.
                                val q = search.trim()
                                fun markKey(a: Account) = a.id + "|" + q.lowercase()
                                val belum = accounts.filter {
                                    usageMap[it.id] == 0 && markKey(it) !in usedMarks
                                }
                                val sudah = accounts.filter {
                                    (usageMap[it.id] ?: 0) > 0 || markKey(it) in usedMarks
                                }
                                val gagal = accounts.filter {
                                    usageMap.containsKey(it.id) &&
                                        usageMap[it.id] == null && markKey(it) !in usedMarks
                                }
                                out.add(UsageHeader(
                                    "Belum dipakai buat \"$q\" (${belum.size} akun)",
                                    "h-belum", section = "belum"))
                                if (usageChecking) out.add(UsageHeader(
                                    "Mengecek ${accounts.size} akun…", "h-cek"))
                                if ("belum" in expandedUsage && belum.isNotEmpty())
                                    out.add(UsageGrid(
                                        belum.map { UsageAcc(it, "Salin", used = false) },
                                        "g-belum"))
                                out.add(UsageHeader(
                                    "Sudah dipakai (${sudah.size} akun)",
                                    "h-sudah", section = "sudah"))
                                if ("sudah" in expandedUsage && sudah.isNotEmpty())
                                    out.add(UsageGrid(sudah.map { a ->
                                        val n = usageMap[a.id] ?: 0
                                        UsageAcc(a,
                                            if (n > 0) "$n cocok" else "manual",
                                            used = true)
                                    }, "g-sudah"))
                                if (gagal.isNotEmpty()) {
                                    out.add(UsageHeader(
                                        "Gagal dicek (${gagal.size} akun)",
                                        "h-gagal", section = "gagal"))
                                    if ("gagal" in expandedUsage)
                                        out.add(UsageGrid(gagal.map {
                                            UsageAcc(it, "gagal cek",
                                                used = true, failed = true)
                                        }, "g-gagal"))
                                }
                                out.add(UsageHeader(
                                    "Email cocok di akun aktif", "h-aktif"))
                                for ((cat, list) in grouped) {
                                    out.add(cat to list.size)
                                    if (cat in expandedCats) out.addAll(list)
                                }
                                out
                            }
                            LazyColumn(Modifier.fillMaxSize(), state = listState) {
                                items(display, key = {
                                    when (it) {
                                        is Msg -> "m" + it.uid
                                        is UsageHeader -> it.key
                                        is UsageGrid -> it.key
                                        else -> "c" + (it as Pair<*, *>).first
                                    }
                                }) { item ->
                                  if (item is UsageHeader) {
                                    val sec = item.section
                                    Row(Modifier.fillMaxWidth()
                                        .then(if (sec != null) Modifier.clickable {
                                            expandedUsage = if (sec in expandedUsage)
                                                expandedUsage - sec else expandedUsage + sec
                                        } else Modifier)
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Text(item.text, color = accent, fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.weight(1f))
                                        if (sec != null) Icon(
                                            if (sec in expandedUsage)
                                                Icons.Filled.KeyboardArrowUp
                                            else Icons.Filled.KeyboardArrowDown, null,
                                            tint = accent, modifier = Modifier.size(20.dp))
                                    }
                                    HorizontalDivider(color = Panel, thickness = 1.dp)
                                  } else if (item is UsageGrid) {
                                    // Grid pil akun 2 kolom: daftar multi-email
                                    // ngga numpuk jadi scroll panjang. Pil
                                    // pertama belum-dipakai disorot aksen,
                                    // ketuk langsung salin buat registrasi.
                                    val q = search.trim()
                                    Column(Modifier.fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        item.rows.chunked(2).forEachIndexed { ri, row ->
                                            Row(Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                row.forEachIndexed { ci, u ->
                                                    val a = u.acc
                                                    val markKey = a.id + "|" + q.lowercase()
                                                    val first = !u.used && ri == 0 && ci == 0
                                                    Column(Modifier.weight(1f)
                                                        .clip(RoundedCornerShape(99.dp))
                                                        .background(if (first) accent else Panel)
                                                        .combinedClickable(
                                                            onClick = {
                                                                if (!u.used) {
                                                                    clipboard.setText(
                                                                        AnnotatedString(a.email))
                                                                    toast = "${a.email} tersalin, siap buat registrasi"
                                                                } else {
                                                                    activeId = a.id
                                                                    Store.setActiveId(ctx, a.id)
                                                                    folder = "Inbox"
                                                                }
                                                            },
                                                            onLongClick = {
                                                                vibrate(ctx)
                                                                when {
                                                                    !u.used -> {
                                                                        usedMarks = Store.setUsedMark(
                                                                            ctx, markKey, true)
                                                                        toast = "${a.email} ditandai sudah dipakai buat \"$q\""
                                                                    }
                                                                    markKey in usedMarks &&
                                                                        (usageMap[a.id] ?: 0) == 0 -> {
                                                                        usedMarks = Store.setUsedMark(
                                                                            ctx, markKey, false)
                                                                        toast = "Tanda manual ${a.email} dihapus"
                                                                    }
                                                                    else -> toast =
                                                                        "Sudah ada email cocok di ${a.email}"
                                                                }
                                                            }
                                                        ).padding(horizontal = 10.dp, vertical = 5.dp)) {
                                                        Text(a.email,
                                                            color = when {
                                                                first -> Bg
                                                                u.used -> Muted
                                                                else -> Txt
                                                            },
                                                            fontSize = 11.sp,
                                                            fontWeight = if (u.used && !first)
                                                                FontWeight.Normal
                                                                else FontWeight.Bold,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis)
                                                        Text(if (first) "Siap dipakai • ketuk salin"
                                                                else u.info,
                                                            color = when {
                                                                first -> Bg
                                                                u.failed -> Color(0xFFFF5252)
                                                                else -> accent
                                                            },
                                                            fontSize = 9.sp,
                                                            fontWeight = FontWeight.Bold)
                                                    }
                                                }
                                                if (row.size == 1) Spacer(Modifier.weight(1f))
                                            }
                                        }
                                    }
                                    HorizontalDivider(color = Panel, thickness = 1.dp)
                                  } else if (item is Pair<*, *>) {
                                    val cat = item.first as String; val n = item.second as Int
                                    Row(Modifier.fillMaxWidth().clickable {
                                        expandedCats = if (cat in expandedCats) expandedCats - cat else expandedCats + cat
                                    }.padding(horizontal = 16.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Text(cat, color = Txt, fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f))
                                        Text("$n cocok", color = accent, fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold)
                                        Icon(if (cat in expandedCats) Icons.Filled.KeyboardArrowUp
                                            else Icons.Filled.KeyboardArrowDown, null,
                                            tint = accent, modifier = Modifier.size(20.dp))
                                    }
                                    HorizontalDivider(color = Panel, thickness = 1.dp)
                                  } else {
                                    val m = item as Msg
                                    MsgRow(
                                        m, accent, selMode, m.uid in checked,
                                        onSwipeTitle = { swipeTitle = it },
                                        onReply = {
                                            compose = Triple(
                                                extractEmail(m.from),
                                                if (m.subject.startsWith("Re:")) m.subject else "Re: ${m.subject}",
                                                "\n\n--- ${m.from} ---\n${m.subject}")
                                        },
                                        onArchive = {
                                            msgs = msgs.filter { it.uid != m.uid }
                                            undoMsg = m
                                            scope.launch {
                                                delay(2000)
                                                if (undoMsg?.uid == m.uid) {
                                                    undoMsg = null
                                                    imapAction(listOf(m.uid), "archive")
                                                }
                                            }
                                        },
                                        onLongPress = { vibrate(ctx); ctxMsg = m }, onVibrate = { vibrate(ctx) },
                                        onCopyOtp = { code ->
                                            clipboard.setText(AnnotatedString(code))
                                            toast = "Kode $code tersalin"
                                        },
                                        onClick = {
                                            if (selMode) {
                                                checked = if (m.uid in checked) checked - m.uid
                                                else checked + m.uid
                                            } else {
                                                openMsg(m)
                                            }
                                        },
                                        onStar = {
                                            val star = !m.starred
                                            msgs = msgs.map {
                                                if (it.uid == m.uid) it.copy(starred = star) else it
                                            }
                                            imapAction(listOf(m.uid), if (star) "star" else "unstar")
                                        },
                                    )
                                    HorizontalDivider(color = Panel, thickness = 1.dp)
                                  }
                                }
                                if (loading && shown.size >= 10) item {
                                    Row(Modifier.fillMaxWidth().padding(16.dp),
                                        horizontalArrangement = Arrangement.Center) {
                                        CircularProgressIndicator(color = accent,
                                            modifier = Modifier.size(20.dp))
                                    }
                                }
                                item { Spacer(Modifier.height(96.dp)) }
                            }
                        }
                    }
                }

                // Burger bulat bawah kiri + tulis bulat bawah kanan (bg sama).
                // Pas list akun keluar burger berubah jadi + tambah akun;
                // list ditutup burger balik ikon burger.
                Box(
                    Modifier.align(Alignment.BottomStart).zIndex(10f)
                        .padding(18.dp).size(52.dp)
                        .clip(CircleShape).background(Panel)
                        .clickable {
                            if (sheetOpen) addOpen = true
                            else { drawerOpen = !drawerOpen; sheetOpen = false }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        if (sheetOpen) Icons.Filled.Add else Icons.Filled.Menu,
                        if (sheetOpen) "Tambah akun" else "Menu",
                        tint = accent, modifier = Modifier.size(30.dp))
                }
                Box(
                    Modifier.align(Alignment.BottomEnd).padding(18.dp).size(52.dp)
                        .clip(CircleShape).background(Panel)
                        .clickable { compose = Store.loadDraft(ctx) },
                    contentAlignment = Alignment.Center
                ) { Icon(Icons.Filled.Edit, "Tulis", tint = accent, modifier = Modifier.size(30.dp)) }

                // Area kosong nutup drawer/sheet
                if (drawerOpen || sheetOpen) {
                    Box(Modifier.fillMaxSize().clickable {
                        drawerOpen = false; sheetOpen = false
                    })
                }

                // Drawer melayang di atas burger (burger kelihatan penuh)
                AnimatedVisibility(
                    visible = drawerOpen,
                    enter = slideInHorizontally(tween(320)) { -it } + fadeIn(tween(320)),
                    exit = slideOutHorizontally(tween(280)) { -it } + fadeOut(tween(280)),
                    modifier = Modifier.align(Alignment.BottomStart)
                ) {
                    Column(
                        Modifier.padding(start = 10.dp, bottom = 92.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        // Panel menu ikon saja 3 baris, urutan dibalik, Inbox bawah
                        Column(
                            Modifier.width(240.dp).clip(FieldShape)
                                .background(Panel).padding(10.dp)
                        ) {
                            val menu = listOf(
                                Triple("Spam", Icons.Filled.Warning, null as String?),
                                Triple("Sent", Icons.AutoMirrored.Filled.Send, null),
                                Triple("Drafts", Icons.Filled.Description, null),
                                Triple("All Mail", Icons.Filled.Email, null),
                                Triple("Outbox", Icons.Filled.Upload, null),
                                Triple("Inbox", Icons.Filled.Inbox,
                                    msgs.count { !it.seen }.takeIf { it > 0 }?.toString()),
                            )
                            menu.chunked(3).forEach { row ->
                                Row(Modifier.fillMaxWidth()) {
                                    row.forEach { (label, icon, badge) ->
                                        val on = folder == label
                                        Column(
                                            Modifier.weight(1f).clickable {
                                                    folder = label; drawerOpen = false; selMode = false
                                                }.padding(vertical = 6.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally
                                        ) {
                                          Box(
                                            Modifier.size(width = 56.dp, height = 40.dp)
                                                .clip(RoundedCornerShape(99.dp))
                                                .background(if (on) accent else Color.Transparent),
                                            contentAlignment = Alignment.Center
                                          ) {
                                            Icon(icon, label,
                                                tint = if (on) Bg else Txt,
                                                modifier = Modifier.size(30.dp))
                                            if (badge != null) {
                                                // Badge lingkaran sempurna, bukan oval
                                                Box(
                                                    Modifier.align(Alignment.TopEnd)
                                                        .size(if (badge.length > 2) 26.dp else 22.dp)
                                                        .clip(CircleShape).background(Bg)
                                                        .border(1.dp, accent, CircleShape),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Text(badge, color = accent, fontSize = 9.sp,
                                                        lineHeight = 9.sp, style = BadgeTextStyle,
                                                        fontWeight = FontWeight.Bold, maxLines = 1)
                                                }
                                            }
                                          }
                                            // Label kecil di bawah ikon (Bos)
                                            Text(label,
                                                color = if (on) accent else Muted,
                                                fontSize = 9.sp, lineHeight = 11.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                }
                            }
                        }
                        // Panel akun bawah drawer (tanpa PP): nama+email aktif,
                        // klik membuka list akun
                        Row(
                            Modifier.width(240.dp).clip(FieldShape)
                                .background(Panel)
                                .clickable { sheetOpen = !sheetOpen }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(active?.name ?: "Belum ada akun", color = Txt,
                                    fontSize = 14.sp, lineHeight = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(active?.email ?: "Klik buat tambah akun", color = Muted,
                                    fontSize = 12.sp, lineHeight = 14.sp, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                            // Badge belum dibaca cuma di panel akun bawah,
                            // buat akun yang dipilih/aktif saja.
                            val activeUnread = active?.let { unreadMap[it.id] } ?: 0
                            if (activeUnread > 0) Box(
                                Modifier.padding(end = 6.dp)
                                    .size(if (activeUnread > 99) 26.dp else 22.dp)
                                    .clip(CircleShape)
                                    .background(accent)
                                    .border(1.dp, Bg, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    if (activeUnread > 99) "99+" else activeUnread.toString(),
                                    color = Bg, fontSize = 9.sp, lineHeight = 9.sp,
                                    style = BadgeTextStyle,
                                    fontWeight = FontWeight.Bold, maxLines = 1)
                            }
                            Icon(Icons.Filled.KeyboardArrowUp, "List akun", tint = accent,
                                modifier = Modifier.size(22.dp))
                        }
                    }
                }

                // List akun muncul di ATAS panel menu (drawer tetap tampil,
                // panel akun tetap di bawah menu), jangan mojok di bawah layar.
                // Tinggi drawer: menu 146 + jarak 10 + panel akun 46 + bawah 92 (di atas burger).
                AnimatedVisibility(
                    visible = sheetOpen,
                    // Buka/nutup kayak tikar: panel list email saja yang
                    // mengembang/menyusut ke bawah, drawer menu tetap tampil.
                    enter = expandVertically(tween(320), expandFrom = Alignment.Bottom) +
                        fadeIn(tween(320)),
                    exit = shrinkVertically(tween(280), shrinkTowards = Alignment.Bottom) +
                        fadeOut(tween(280)),
                    modifier = Modifier.align(Alignment.BottomStart)
                ) {
                    // Lebar panel list email sama persis panel menu (240dp),
                    // tingginya dipendekin (maks 240dp, sisanya scroll).
                    Box(
                        Modifier.padding(start = 10.dp, bottom = 304.dp)
                            .width(240.dp)
                            .clip(FieldShape).background(Panel).padding(8.dp)
                    ) {
                        Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
                            // Strip di atas panel: klik nutup panel list email
                            // saja ke bawah kayak tikar, menu tetap kebuka.
                            Box(
                                Modifier.fillMaxWidth().height(20.dp)
                                    .clickable { sheetOpen = false },
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    Modifier.width(34.dp).height(4.dp)
                                        .clip(RoundedCornerShape(99.dp))
                                        .background(Color(0xFF4A4270))
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            accounts.chunked(2).forEach { row ->
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    row.forEach { acc ->
                                        val on = acc.id == active?.id
                                        Column(
                                            Modifier.weight(1f)
                                                .combinedClickable(
                                                    onClick = {
                                                        activeId = acc.id
                                                        Store.setActiveId(ctx, acc.id)
                                                        // list tak nutup, bg pindah
                                                    },
                                                    onLongClick = { vibrate(ctx); ctxAcc = acc },
                                                )
                                        ) {
                                            // Pil background terpilih presisi pas nama,
                                            // ngga kepanjangan kosong selebar sel.
                                            // Panel 6 kolom agak tinggi: padding
                                            // vertikal pil lebih lega.
                                            Box(
                                                Modifier.clip(RoundedCornerShape(99.dp))
                                                    .background(if (on) accent else Color.Transparent)
                                                    .padding(
                                                        horizontal = 4.dp,
                                                        vertical = if (accCols >= 6) 5.dp else 4.dp
                                                    )
                                            ) {
                                                // List akun nama doang bersih, tanpa badge.
                                                // Badge cuma di panel akun bawah akun aktif.
                                                Text(acc.name,
                                                    // Teks gede presisi per kolom
fontSize = 13.sp, lineHeight = 16.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = if (on) Bg else Txt,
                                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                    }
                                    repeat(2 - row.size) { Spacer(Modifier.weight(1f)) }
                                }
                                Spacer(Modifier.height(if (accCols >= 6) 6.dp else 4.dp))
                            }
                            if (accounts.isEmpty())
                                Text("Belum ada akun", color = Muted, fontSize = 12.sp)
                        }
                    }
                }

                // Urungkan arsip 2 detik
                if (undoMsg != null) {
                    Row(
                        Modifier.align(Alignment.BottomCenter).padding(bottom = 86.dp)
                            .clip(RoundedCornerShape(14.dp)).background(Cell)
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Diarsipkan", color = Txt, fontSize = 13.sp)
                        Text("Urungkan", color = accent, fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable {
                                undoMsg?.let { msgs = (msgs + it).newestFirst() }
                                undoMsg = null
                            })
                    }
                }
            }
            if (toast != null) {
                Box(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 140.dp)
                        .clip(RoundedCornerShape(14.dp)).background(Cell)
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                ) { Text(toast!!, color = Txt, fontSize = 13.sp) }
            }
        }
    }

    // Popup tekan lama pesan (tanpa Balas/Arsip)
    ctxMsg?.let { m ->
        AlertDialog(
            onDismissRequest = { ctxMsg = null },
            containerColor = Cell,
            title = { Text(m.subject, color = Txt, fontSize = 15.sp, maxLines = 2) },
            text = {
                Column {
                    listOf("Balas semua", "Teruskan", "Tandai belum dibaca", "Bintang",
                        "Spam", "Blokir pengirim", "Hapus").forEach { opt ->
                        Text(opt, color = Txt, fontSize = 14.sp,
                            modifier = Modifier.fillMaxWidth().clickable {
                                ctxMsg = null
                                when (opt) {
                                    "Balas semua" -> compose = Triple(
                                        replyAllTo(m, active?.email ?: ""),
                                        "Re: ${m.subject}", "\n\n--- ${m.from} ---\n${m.subject}")
                                    "Teruskan" -> compose = Triple("",
                                        "Fwd: ${m.subject}", "\n\n--- ${m.from} ---\n${m.subject}")
                                    "Tandai belum dibaca" -> {
                                        msgs = msgs.map {
                                            if (it.uid == m.uid) it.copy(seen = false) else it
                                        }
                                        imapAction(listOf(m.uid), "unseen")
                                    }
                                    "Bintang" -> {
                                        val star = !m.starred
                                        msgs = msgs.map {
                                            if (it.uid == m.uid) it.copy(starred = star) else it
                                        }
                                        imapAction(listOf(m.uid), if (star) "star" else "unstar")
                                    }
                                    "Spam", "Blokir pengirim" -> {
                                        msgs = msgs.filter { it.uid != m.uid }
                                        imapAction(listOf(m.uid), "spam")
                                        if (opt == "Blokir pengirim")
                                            toast = "Dipindah ke Spam"
                                    }
                                    "Hapus" -> { selMode = true; checked = setOf(m.uid) }
                                }
                            }.padding(vertical = 10.dp))
                    }
                }
            },
            confirmButton = {},
        )
    }

    // Menu tekan lama akun
    ctxAcc?.let { acc ->
        AlertDialog(
            onDismissRequest = { ctxAcc = null },
            containerColor = Cell,
            title = { Text(acc.email, color = Txt, fontSize = 15.sp) },
            text = {
                Column {
                    Text("Edit nama", color = Txt, modifier = Modifier.fillMaxWidth()
                        .clickable { ctxAcc = null; editAcc = acc }.padding(vertical = 10.dp))
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Notifikasi", color = Txt, modifier = Modifier.weight(1f))
                        Switch(acc.notif, { v ->
                            accounts = accounts.map {
                                if (it.id == acc.id) it.copy(notif = v) else it
                            }.toMutableList()
                            Store.saveAccounts(ctx, accounts)
                            ctxAcc = acc.copy(notif = v)
                        })
                    }
                    Text("Hapus akun", color = Color(0xFFFF8A80),
                        modifier = Modifier.fillMaxWidth().clickable {
                            accounts = accounts.filter { it.id != acc.id }.toMutableList()
                            Store.saveAccounts(ctx, accounts)
                            if (activeId == acc.id) {
                                activeId = accounts.firstOrNull()?.id ?: ""
                                Store.setActiveId(ctx, activeId)
                            }
                            ctxAcc = null
                        }.padding(vertical = 10.dp))
                }
            },
            confirmButton = {},
        )
    }

    editAcc?.let { acc ->
        var name by remember(acc.id) { mutableStateOf(acc.name) }
        AlertDialog(
            onDismissRequest = { editAcc = null },
            containerColor = Cell,
            title = { Text("Edit nama", color = Txt) },
            text = {
                OutlinedTextField(name, { name = it }, singleLine = true,
                    label = { Text("Nama") }, shape = FieldShape, colors = fieldColors())
            },
            confirmButton = {
                TextButton(onClick = {
                    accounts = accounts.map {
                        if (it.id == acc.id) it.copy(name = name.ifBlank { it.name }) else it
                    }.toMutableList()
                    Store.saveAccounts(ctx, accounts); editAcc = null
                }) { Text("Simpan", color = accent) }
            },
            dismissButton = {
                TextButton(onClick = { editAcc = null }) { Text("Batal", color = Muted) }
            },
        )
    }

    pickBackupMode?.let { mode ->
        AccountPickDialog(
            title = "Backup akun mana saja?",
            accounts = accounts.map { Triple(it.id, it.name, it.email) },
            confirmLabel = "Backup",
            accent = accent,
            onDismiss = { pickBackupMode = null },
            onConfirm = { ids ->
                pickBackupMode = null
                if (mode == "file") {
                    pendingExportIds = ids
                    exportLauncher.launch("emai-backup.json")
                } else if (AutoBackup.driveAccounts(ctx).isEmpty()) {
                    scope.launch {
                        backupStatus = "Backup jalan…"
                        backupStatus = withContext(Dispatchers.IO) {
                            runCatching { AutoBackup.runNow(ctx, ids) }
                                .getOrElse { "Backup gagal: ${it.message}" }
                        }
                        toast = backupStatus
                    }
                } else {
                    // Lanjut pilih akun tujuan Drive buat nyimpan backup
                    pickDriveBackupIds = ids
                }
            })
    }
    pickDriveBackupIds?.let { ids ->
        DriveAccountPickDialog(
            title = "Simpan backup ke Drive akun mana?",
            accounts = AutoBackup.driveAccounts(ctx)
                .map { Triple(it.id, it.name, it.email) },
            defaultId = AutoBackup.savedDriveAccountId(ctx) ?: activeId,
            confirmLabel = "Backup",
            accent = accent,
            onDismiss = { pickDriveBackupIds = null },
            onConfirm = { driveId ->
                pickDriveBackupIds = null
                scope.launch {
                    backupStatus = "Backup jalan…"
                    backupStatus = withContext(Dispatchers.IO) {
                        runCatching { AutoBackup.runNow(ctx, ids, driveId) }
                            .getOrElse { "Backup gagal: ${it.message}" }
                    }
                    toast = backupStatus
                }
            })
    }
    if (pickDriveRestore) {
        DriveAccountPickDialog(
            title = "Ambil backup dari Drive akun mana?",
            accounts = accounts.filter {
                it.refreshToken.isNotBlank() ||
                    it.email.endsWith("@gmail.com", true) ||
                    it.email.endsWith("@googlemail.com", true)
            }.ifEmpty { accounts }
                .map { Triple(it.id, it.name, it.email) },
            defaultId = AutoBackup.savedDriveAccountId(ctx) ?: activeId,
            confirmLabel = "Ambil",
            accent = accent,
            onDismiss = { pickDriveRestore = false },
            onConfirm = { driveId ->
                pickDriveRestore = false
                scope.launch {
                    toast = "Ambil backup Drive…"
                    val text = withContext(Dispatchers.IO) {
                        runCatching { AutoBackup.driveText(ctx, driveId) }.getOrNull()
                    }
                    if (text != null) pickRestoreText = text
                    else toast = "Restore Drive gagal / belum ada backup"
                }
            })
    }
    pickRestoreText?.let { text ->
        AccountPickDialog(
            title = "Restore akun mana saja?",
            accounts = Backup.accountsIn(text),
            confirmLabel = "Restore",
            accent = accent,
            onDismiss = { pickRestoreText = null },
            onConfirm = { ids ->
                pickRestoreText = null
                if (Backup.importFromText(ctx, text, ids)) {
                    accounts = Store.loadAccounts(ctx)
                    activeId = Store.activeId(ctx)
                    dynamic = Store.setting(ctx, "dynamic", true)
                    notif = Store.setting(ctx, "notif", true)
                    // Langsung buka inbox akun hasil restore + sinkron.
                    // refresh() tanpa target memakai akun lama (stale),
                    // jadi target disebut eksplisit.
                    settingsOpen = false; drawerOpen = false; sheetOpen = false
                    folder = "Inbox"; reading = null; search = ""
                    val restored = accounts.firstOrNull { it.id == activeId }
                        ?: accounts.firstOrNull()
                    toast = "Restore berhasil, langsung masuk"
                    if (restored != null) refresh(restored, "Inbox", limit = 10)
                } else toast = "Restore gagal"
            })
    }
    if (addOpen) {
        AddAccountDialog(accent,
            existing = accounts.map { it.email },
            onDismiss = { addOpen = false },
            onSave = { acc, done ->
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { ImapClient(acc).testLogin() }
                        accounts = (accounts.filter {
                    !it.email.equals(acc.email, true) } + acc).toMutableList()
                        Store.saveAccounts(ctx, accounts)
                        activeId = acc.id; Store.setActiveId(ctx, acc.id)
                        addOpen = false; sheetOpen = false; drawerOpen = false
                        folder = "Inbox"
                        toast = "Akun tersambung, sinkron…"
                        refresh(acc, "Inbox")
                    } catch (e: Exception) {
                        val m = e.message ?: e.javaClass.simpleName
                        done(
                            if (m.contains("AUTHENTICATIONFAILED", true) ||
                                m.contains("Invalid credentials", true)
                            ) "Login gagal: email/password ditolak server. Gmail wajib " +
                                "App Password (bukan password utama): myaccount.google.com/apppasswords. " +
                                "Detail: $m"
                            else "Login gagal: $m"
                        )
                    }
                }
            })
    }
}

fun extractEmail(from: String): String =
    Regex("""[\w.+-]+@[\w-]+\.[\w.]+""").find(from)?.value ?: from

fun allEmails(s: String): List<String> =
    Regex("""[\w.+-]+@[\w-]+\.[\w.]+""").findAll(s).map { it.value }.toList()

/** Balas semua beneran: pengirim + semua penerima To/Cc, kecuali akun sendiri. */
fun replyAllTo(m: Msg, own: String): String =
    (allEmails(m.from) + allEmails(m.to) + allEmails(m.cc))
        .distinctBy { it.lowercase() }
        .filter { !it.equals(own, true) }
        .joinToString(", ")

fun openAttachment(ctx: Context, a: Attachment): Boolean = runCatching {
    val dir = File(ctx.cacheDir, "attachments").apply { mkdirs() }
    val f = File(dir, a.name.replace(Regex("""[^\w.\- ]"""), "_"))
    f.writeBytes(a.bytes)
    val uri = FileProvider.getUriForFile(ctx, "com.emai.id.fileprovider", f)
    ctx.startActivity(Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, a.mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    })
    true
}.getOrDefault(false)

fun downloadAttachment(ctx: Context, a: Attachment): Boolean = runCatching {
    if (Build.VERSION.SDK_INT >= 29) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, a.name)
            put(MediaStore.Downloads.MIME_TYPE, a.mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = ctx.contentResolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
        ctx.contentResolver.openOutputStream(uri)?.use { it.write(a.bytes) } ?: return false
        true
    } else openAttachment(ctx, a)
}.getOrDefault(false)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MsgRow(
    m: Msg, accent: Color, selMode: Boolean, checked: Boolean,
    onSwipeTitle: (String?) -> Unit, onReply: () -> Unit, onArchive: () -> Unit,
    onLongPress: () -> Unit, onClick: () -> Unit, onStar: () -> Unit,
    onVibrate: () -> Unit = {}, onCopyOtp: (String) -> Unit = {},
) {
    var dx by remember(m.uid) { mutableFloatStateOf(0f) }
    var buzzed by remember(m.uid) { mutableStateOf(false) }
    val density = LocalDensity.current
    val threshold = with(density) { 110.dp.toPx() }
    Row(
        Modifier.fillMaxWidth()
            .offset { IntOffset(dx.roundToInt(), 0) }
            .background(when {
                dx > 40 -> Color(0xFF2E4A3A)
                dx < -40 -> Color(0xFF3A3660)
                else -> Color.Transparent
            })
            .pointerInput(m.uid, selMode) {
                if (!selMode) detectHorizontalDragGestures(
                    onDragEnd = {
                        when {
                            dx > threshold -> { onVibrate(); onArchive() }
                            dx < -threshold -> { onVibrate(); onReply() }
                        }
                        dx = 0f; buzzed = false; onSwipeTitle(null)
                    },
                    onDragCancel = { dx = 0f; buzzed = false; onSwipeTitle(null) },
                ) { _, drag ->
                    dx += drag
                    if (!buzzed && kotlin.math.abs(dx) > threshold) {
                        buzzed = true; onVibrate()
                    }
                    onSwipeTitle(when {
                        dx > 40 -> "Arsip"
                        dx < -40 -> "Balas"
                        else -> null
                    })
                }
            }
            .combinedClickable(onClick = onClick, onLongClick = onLongPress)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (selMode) {
            Box(
                Modifier.size(20.dp).clip(RoundedCornerShape(6.dp))
                    .background(if (checked) accent else Color.Transparent)
                    .border(2.dp, if (checked) accent else Muted, RoundedCornerShape(6.dp)),
                contentAlignment = Alignment.Center
            ) {
                if (checked) Text("✓", color = Bg, fontSize = 13.sp,
                    fontWeight = FontWeight.Bold)
            }
        }
        if (!selMode) {
            Box(Modifier.size(8.dp).clip(CircleShape)
                .background(if (m.seen) Color.Transparent else accent))
        }
        Column(Modifier.weight(1f)) {
            Row {
                Text(
                    m.from.substringBefore("<").trim().ifBlank { m.from },
                    color = if (m.seen) Muted else Txt, fontSize = 12.5.sp,
                    fontWeight = if (m.seen) FontWeight.Normal else FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(m.date, color = Muted, fontSize = 11.sp)
            }
            Text(
                m.subject, color = if (m.seen) Muted else Txt, fontSize = 12.sp,
                fontWeight = if (m.seen) FontWeight.Normal else FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 1.dp)
            )
            extractOtp(m.subject)?.let { code ->
                Text("Salin kode $code", color = Bg, fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 5.dp).clip(FieldShape)
                        .background(accent).clickable { onCopyOtp(code) }
                        .padding(horizontal = 10.dp, vertical = 4.dp))
            }
        }
        if (m.hasAttach) Icon(Icons.Filled.AttachFile, "Ada lampiran",
            tint = Muted, modifier = Modifier.size(16.dp))
        Icon(
            if (m.starred) Icons.Filled.Star else Icons.Filled.StarBorder,
            "Bintang", tint = if (m.starred) accent else Muted,
            modifier = Modifier.size(19.dp).clickable { onStar() }
        )
    }
}

@Composable
fun SettingsScreen(
    accent: Color, dynamic: Boolean, notif: Boolean, realtime: Boolean = true,
    bubble: Boolean = false, accCols: Int = 4,
    onBack: () -> Unit, onDynamic: (Boolean) -> Unit, onNotif: (Boolean) -> Unit,
    onRealtime: (Boolean) -> Unit = {}, onBubble: (Boolean) -> Unit = {},
    onAccCols: (Int) -> Unit = {},
    onBackup: () -> Unit, onRestore: () -> Unit,
    backupStatus: String = "",
    onBackupNow: () -> Unit = {}, onRestoreLocal: () -> Unit = {},
    onRestoreDrive: () -> Unit = {},
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Kembali", tint = Txt,
                modifier = Modifier.size(22.dp).clickable { onBack() })
            Text("Pengaturan", color = Txt, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
        }
        Column(
            Modifier.padding(horizontal = 12.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Backup paling atas, ikon aja sebaris
            Column(Modifier.clip(RoundedCornerShape(22.dp)).background(Panel).padding(8.dp)) {
                Text("Backup", color = accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                Row(
                    Modifier.padding(horizontal = 12.dp).padding(bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(Cell)
                            .clickable { onBackup() }.padding(vertical = 14.dp),
                        contentAlignment = Alignment.Center
                    ) { Icon(Icons.Filled.Upload, "Backup semua sesi", tint = accent, modifier = Modifier.size(22.dp)) }
                    Box(
                        Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(Cell)
                            .clickable { onRestore() }.padding(vertical = 14.dp),
                        contentAlignment = Alignment.Center
                    ) { Icon(Icons.Filled.Download, "Restore backup", tint = accent, modifier = Modifier.size(22.dp)) }
                }
                // Backup otomatis lokal (Download/EmAi) + Google Drive folder EmAi
                Column(Modifier.padding(horizontal = 12.dp).padding(bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (backupStatus.isBlank())
                            "Otomatis 1 minggu sekali ke Download/EmAi + Google Drive"
                        else "Terakhir: $backupStatus",
                        color = Muted, fontSize = 11.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.weight(1f).heightIn(min = 44.dp).clip(FieldShape).background(accent)
                            .clickable { onBackupNow() }.padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center) {
                            Text("Backup sekarang", color = Bg, fontSize = 12.sp,
                                fontWeight = FontWeight.Bold)
                        }
                        Box(Modifier.weight(1f).heightIn(min = 44.dp).clip(FieldShape).background(Cell)
                            .clickable { onRestoreLocal() }.padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center) {
                            Text("Restore lokal", color = Txt, fontSize = 12.sp,
                                fontWeight = FontWeight.Bold)
                        }
                        Box(Modifier.weight(1f).heightIn(min = 44.dp).clip(FieldShape).background(Cell)
                            .clickable { onRestoreDrive() }.padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center) {
                            Text("Restore Drive", color = Txt, fontSize = 12.sp,
                                fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
            Column(Modifier.clip(RoundedCornerShape(22.dp)).background(Panel).padding(8.dp)) {
                Text("Umum", color = accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                SettingRow(Icons.Filled.Palette, "Tema warna dinamis", null, dynamic, onDynamic)
                SettingRow(Icons.Filled.Notifications, "Notifikasi", null, notif, onNotif,
                    accent = accent, clickableIcon = true)
                SettingRow(Icons.Filled.Bolt, "Realtime OTP",
                    "Kode OTP langsung muncul, tanpa nunggu", realtime, onRealtime,
                    accent = accent, clickableIcon = true)
                SettingRow(Icons.Filled.ChatBubble, "Bubble OTP",
                    "Pop-up melayang di atas app lain, klik salin kode",
                    bubble, onBubble, accent = accent, clickableIcon = true)
                // Optimasi baterai aktif = alarm/keepalive bisa meleset
                // dan TECNO bisa membunuh pemantau: prompt matikan,
                // status terdegradasi ditampilkan jujur.
                val settingsCtx = androidx.compose.ui.platform.LocalContext.current
                val batteryOk = remember(Unit) {
                    (settingsCtx.getSystemService(Context.POWER_SERVICE)
                        as android.os.PowerManager)
                        .isIgnoringBatteryOptimizations(settingsCtx.packageName)
                }
                if (!batteryOk) {
                    Box(Modifier.padding(horizontal = 12.dp).padding(bottom = 10.dp)
                        .fillMaxWidth().heightIn(min = 44.dp).clip(FieldShape)
                        .background(Cell).clickable {
                            runCatching {
                                settingsCtx.startActivity(Intent(
                                    android.provider.Settings
                                        .ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    android.net.Uri.parse(
                                        "package:${settingsCtx.packageName}")))
                            }.onFailure {
                                runCatching {
                                    settingsCtx.startActivity(Intent(
                                        android.provider.Settings
                                            .ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                }
                            }
                        }
                        .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center) {
                        Text("Matikan optimasi baterai (push terdegradasi)",
                            color = accent, fontSize = 12.sp,
                            fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
fun SettingRow(icon: ImageVector, title: String, sub: String?,
               value: Boolean, onChange: (Boolean) -> Unit,
               accent: Color = AccentCur, clickableIcon: Boolean = false) {
    Row(
        Modifier.fillMaxWidth().padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Icon(icon, title,
            tint = if (clickableIcon) (if (value) accent else Color.Gray) else Txt,
            modifier = Modifier.size(24.dp).then(
                if (clickableIcon) Modifier.clickable { onChange(!value) } else Modifier))
        Column(Modifier.weight(1f)) {
            Text(title, color = Txt, fontSize = 14.sp)
            if (sub != null) Text(sub, color = Muted, fontSize = 12.sp)
        }
        Switch(value, onChange, colors = SwitchDefaults.colors(
            checkedTrackColor = accent, checkedThumbColor = Bg,
            uncheckedTrackColor = Cell, uncheckedThumbColor = Muted,
            uncheckedBorderColor = Muted.copy(alpha = 0.5f)))
    }
}

@Composable
fun ComposeScreen(
    accent: Color, init: Triple<String, String, String>,
    onBack: () -> Unit,
    onDraft: (String, String, String) -> Unit = { _, _, _ -> },
    onSend: (String, String, String, List<Attachment>) -> Unit,
) {
    var to by remember { mutableStateOf(init.first) }
    var subj by remember { mutableStateOf(init.second) }
    var body by remember { mutableStateOf(init.third) }
    var atts by remember { mutableStateOf<List<Attachment>>(emptyList()) }
    val ctx = LocalContext.current
    val pickAtt = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val picked = uris.mapNotNull { uri ->
            runCatching {
                val name = ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(
                        c.getColumnIndexOrThrow(android.provider.OpenableColumns.DISPLAY_NAME))
                    else null
                } ?: "lampiran"
                val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return@runCatching null
                if (bytes.size > 15_000_000) null
                else Attachment(name, ctx.contentResolver.getType(uri)
                    ?: "application/octet-stream", bytes)
            }.getOrNull()
        }
        atts = atts + picked
    }
    LaunchedEffect(to, subj, body) { delay(500); onDraft(to, subj, body) }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Kembali", tint = Txt,
                modifier = Modifier.size(22.dp).clickable { onBack() })
            Text("Tulis email", color = Txt, fontSize = 19.sp,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Icon(Icons.Filled.AttachFile, "Lampiran", tint = accent,
                modifier = Modifier.size(22.dp).clickable {
                    pickAtt.launch(arrayOf("*/*"))
                })
            Icon(Icons.AutoMirrored.Filled.Send, "Kirim", tint = accent,
                modifier = Modifier.size(22.dp).clickable { onSend(to, subj, body, atts) })
        }
        OutlinedTextField(to, { to = it }, Modifier.fillMaxWidth(),
            label = { Text("Ke") }, singleLine = true, shape = FieldShape, colors = fieldColors())
        OutlinedTextField(subj, { subj = it }, Modifier.fillMaxWidth(),
            label = { Text("Subjek") }, singleLine = true, shape = FieldShape, colors = fieldColors())
        atts.forEach { a ->
            Row(Modifier.fillMaxWidth().clip(FieldShape).background(Cell)
                .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Filled.AttachFile, null, tint = accent,
                    modifier = Modifier.size(18.dp))
                Text("${a.name} (${a.bytes.size / 1024} KB)", color = Txt,
                    fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f))
                Icon(Icons.Filled.Close, "Hapus lampiran", tint = Muted,
                    modifier = Modifier.size(18.dp).clickable { atts = atts - a })
            }
        }
        OutlinedTextField(body, { body = it },
            Modifier.fillMaxWidth().weight(1f), label = { Text("Isi") }, shape = FieldShape, colors = fieldColors())
    }
}

@Composable
fun AddAccountDialog(
    accent: Color, existing: List<String>, onDismiss: () -> Unit,
    onSave: (Account, (String) -> Unit) -> Unit,
) {
    var email by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val isGmail = email.endsWith("@gmail.com", true) ||
        email.endsWith("@googlemail.com", true)
    // Panel kecil presisi (Bos): lebar maks 320dp, padding rapat.
    Dialog(onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.fillMaxWidth(0.86f).widthIn(max = 320.dp)
                .clip(RoundedCornerShape(20.dp)).background(Cell)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Tambah akun", color = Txt, fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold)
            OutlinedTextField(email, { email = it.trim() },
                Modifier.fillMaxWidth(), label = { Text("Email") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Email),
                shape = FieldShape, colors = fieldColors())
            // Auto detek email yang diketik (Bos): sudah ada/sudah login
            // di EmAil atau belum, plus saran email lama yang mirip biar
            // ngga lupa nama. Titik di nama Gmail diabaikan (sama saja).
            fun norm(e: String): String {
                val parts = e.trim().lowercase().split("@", limit = 2)
                return if (parts.size == 2)
                    parts[0].replace(".", "") + "@" + parts[1] else parts[0]
            }
            val q = email.trim()
            val exact = q.isNotEmpty() && existing.any { norm(it) == norm(q) }
            val saran = if (q.length >= 2 && !exact)
                existing.filter { norm(it).contains(norm(q).substringBefore("@")) }
                    .take(6) else emptyList()
            when {
                exact -> Text("✓ Sudah ada di EmAil, sudah login",
                    color = accent, fontSize = 11.sp,
                    fontWeight = FontWeight.Bold)
                saran.isNotEmpty() -> {
                    Text("Email lama yang mirip, ketuk buat isi:",
                        color = Muted, fontSize = 11.sp)
                    saran.chunked(2).forEach { row ->
                        Row(Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            row.forEach { e ->
                                Box(Modifier.weight(1f)
                                    .clip(RoundedCornerShape(99.dp))
                                    .background(Panel)
                                    .clickable { email = e }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)) {
                                    Text(e, color = Txt, fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (row.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
                q.contains("@") -> Text("Belum ada di EmAil, email baru",
                    color = Muted, fontSize = 11.sp)
            }
            if (isGmail) {
                Button(
                    onClick = {
                        if (!OAuthConfig.configured) {
                            err = "Login Google belum aktif: Client ID " +
                                "OAuth belum diisi di app."
                        } else {
                            err = null
                            GoogleOAuth.start(ctx, email)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = accent, contentColor = Bg),
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = FieldShape,
                ) { Text("Masuk dengan Google", fontSize = 13.sp) }
            } else if (email.contains("@")) {
                OutlinedTextField(pass, { pass = it },
                    Modifier.fillMaxWidth(),
                    label = { Text("Password aplikasi") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password),
                    shape = FieldShape, colors = fieldColors())
            }
            if (err != null) Text(err!!, color = Color(0xFFFF8A80),
                fontSize = 12.sp)
            Row(Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically) {
                if (busy) CircularProgressIndicator(color = accent,
                    modifier = Modifier.size(18.dp))
                TextButton(onClick = onDismiss) {
                    Text("Batal", color = Muted, fontSize = 13.sp)
                }
                if (!isGmail) TextButton(
                    enabled = !busy && email.contains("@") &&
                        pass.isNotEmpty(),
                    onClick = {
                        busy = true; err = null
                        onSave(
                            Account(
                                id = System.currentTimeMillis().toString(),
                                name = email.substringBefore("@"),
                                email = email, pass = pass,
                                imapHost = "imap." +
                                    email.substringAfter("@"),
                                smtpHost = "smtp." +
                                    email.substringAfter("@"),
                            )
                        ) { e -> busy = false; err = e }
                    }) { Text("Sambungkan", color = accent,
                        fontSize = 13.sp) }
            }
        }
    }
}

@Composable
fun AccountPickDialog(
    title: String, accounts: List<Triple<String, String, String>>,
    confirmLabel: String, accent: Color,
    onDismiss: () -> Unit, onConfirm: (Set<String>) -> Unit,
) {
    var checked by remember(accounts) {
        mutableStateOf(accounts.map { it.first }.toSet())
    }
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Cell,
        title = { Text(title, color = Txt, fontSize = 16.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (accounts.isEmpty())
                    Text("Tidak ada akun", color = Muted, fontSize = 13.sp)
                accounts.forEach { (id, name, email) ->
                    Row(Modifier.fillMaxWidth().clip(FieldShape)
                        .clickable {
                            checked = if (id in checked) checked - id else checked + id
                        }.padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Checkbox(checked = id in checked, onCheckedChange = {
                            checked = if (it) checked + id else checked - id
                        }, colors = CheckboxDefaults.colors(
                            checkedColor = accent, checkmarkColor = Bg,
                            uncheckedColor = Muted))
                        Column {
                            Text(name, color = Txt, fontSize = 14.sp,
                                fontWeight = FontWeight.Bold, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                            Text(email, color = Muted, fontSize = 12.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = checked.isNotEmpty(),
                onClick = { onConfirm(checked) }) {
                Text(confirmLabel, color = accent, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Batal", color = Muted) }
        },
    )
}

/** Pilih satu akun Gmail tujuan/sumber Drive (radio, bukan centang banyak). */
@Composable
fun DriveAccountPickDialog(
    title: String, accounts: List<Triple<String, String, String>>,
    defaultId: String?, confirmLabel: String, accent: Color,
    onDismiss: () -> Unit, onConfirm: (String) -> Unit,
) {
    var selected by remember(accounts, defaultId) {
        mutableStateOf(
            accounts.firstOrNull { it.first == defaultId }?.first
                ?: accounts.firstOrNull()?.first
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Cell,
        title = { Text(title, color = Txt, fontSize = 16.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (accounts.isEmpty())
                    Text("Tidak ada akun Google", color = Muted, fontSize = 13.sp)
                accounts.forEach { (id, name, email) ->
                    Row(Modifier.fillMaxWidth().clip(FieldShape)
                        .clickable { selected = id }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        RadioButton(selected = selected == id,
                            onClick = { selected = id },
                            colors = RadioButtonDefaults.colors(
                                selectedColor = accent, unselectedColor = Muted))
                        Column {
                            Text(name, color = Txt, fontSize = 14.sp,
                                fontWeight = FontWeight.Bold, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                            Text(email, color = Muted, fontSize = 12.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = selected != null,
                onClick = { selected?.let(onConfirm) }) {
                Text(confirmLabel, color = accent, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Batal", color = Muted) }
        },
    )
}
