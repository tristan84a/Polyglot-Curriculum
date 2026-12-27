package com.tristan.polyglot

import android.content.Context
import android.content.SharedPreferences
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.width
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import androidx.compose.runtime.rememberCoroutineScope
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tristan.polyglot.ui.theme.PolyglotTheme
import java.text.Normalizer
import kotlin.math.roundToInt
import kotlin.random.Random
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import java.time.Instant
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.Checkbox
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.saveable.rememberSaveable


private data class FlagArtwork(val bitmap: Bitmap, val opaque: Boolean)

private fun loadFlagArtwork(context: Context, folder: Uri, language: String): FlagArtwork? {
    return try {
        val resolver = context.contentResolver
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            folder, DocumentsContract.getTreeDocumentId(folder)
        )
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        var document: Uri? = null
        resolver.query(children, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == "$language.png") {
                    document = DocumentsContract.buildDocumentUriUsingTree(folder, cursor.getString(0))
                    break
                }
            }
        }
        val uri = document ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 512) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: return null
        var opaque = true
        if (bitmap.hasAlpha()) {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            opaque = pixels.all { (it ushr 24) == 255 }
        }
        FlagArtwork(bitmap, opaque)
    } catch (_: Exception) { null }
}

@Composable
private fun FlagArtworkView(artwork: FlagArtwork) {
    val ratio = artwork.bitmap.width.toFloat() / artwork.bitmap.height
    val width = minOf(70f, 50f * ratio)
    val height = minOf(50f, 70f / ratio)
    Box(
        modifier = Modifier.width(76.dp).height(56.dp)
            .background(MaterialTheme.colorScheme.surface),
        contentAlignment = Alignment.Center
    ) {
        Image(
            bitmap = artwork.bitmap.asImageBitmap(),
            contentDescription = "Language flag or symbol",
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(width.dp, height.dp).then(
                if (artwork.opaque) Modifier.border(0.5.dp, Color(0xFF999999)) else Modifier
            )
        )
    }
}

data class VocabCard(
    val id: Int,
    val language: String,
    val englishPrompt: String,
    val target: String,
    val inputHint: String,
    val partOfSpeech: String,
    var weight: Int,
    val active: Boolean,
    var lastShown: Long? = null
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            PolyglotTheme {
                StudyScreen(applicationContext)
            }
        }
    }
}

@Composable
fun StudyScreen(context: Context) {

    val preferences = remember {
        context.getSharedPreferences(
            "polyglot_state",
            Context.MODE_PRIVATE
        )
    }

    // Read the 200 vocabulary records from the bundled CSV.
    var cards by remember {
        mutableStateOf(
            loadCardsFromCsv(context)
        )
    }
    // V2: exclusions persist; newly imported languages are included by default.
    val availableLanguages = cards.map { it.language }.distinct().sorted()
    var excludedLanguages by remember {
        mutableStateOf(preferences.getStringSet("excluded_study_languages", emptySet())!!.toSet())
    }
    var showLanguagePicker by remember { mutableStateOf(false) }
    var languageSearch by remember { mutableStateOf("") }
    val studyCards = cards.filter { it.language !in excludedLanguages }
    var currentCard by remember {
        mutableStateOf(selectScheduledCard(studyCards, emptyMap(), emptyMap(), null).first)
    }

    var answer by remember {
        mutableStateOf("")
    }

    var submitted by remember {
        mutableStateOf(false)
    }

    var wasCorrect by remember {
        mutableStateOf<Boolean?>(null)
    }

    var oldWeight by remember {
        mutableStateOf<Int?>(null)
    }

    var newWeight by remember {
        mutableStateOf<Int?>(null)
    }

    var languageCounters by remember {
        mutableStateOf(cards.map { it.language }.distinct().associateWith {
            preferences.getInt("counter_$it", 3)
        })
    }
    var languageWeights by remember {
        mutableStateOf(cards.map { it.language }.distinct().associateWith {
            preferences.getInt("language_weight_$it", 100)
        })
    }
    var currentCardIsNew by remember { mutableStateOf(currentCard?.lastShown == null) }
    var importMessage by remember { mutableStateOf<String?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }
    var menuPage by remember { mutableStateOf("main") }
    var showLocaleEditor by remember { mutableStateOf(false) }
    var localeRevision by remember { mutableStateOf(0) }
    var flagFolder by remember {
        mutableStateOf(preferences.getString("flag_folder", null)?.takeIf { it.isNotBlank() })
    }
    var flagRefresh by remember { mutableStateOf(0) }
    val flagCache = remember(flagFolder, flagRefresh) { mutableMapOf<String, FlagArtwork?>() }
    val flagFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                flagFolder = uri.toString()
                preferences.edit().putString("flag_folder", flagFolder).apply()
                flagRefresh++
            } catch (_: Exception) {
                importMessage = "Could not retain access to the selected flag folder."
            }
        }
    }
    var answerFontSize by remember {
        mutableStateOf(preferences.getInt("answer_font_size", 30).coerceIn(20, 42))
    }
    var replaceConfirmation by remember { mutableStateOf(false) }
    var clearConfirmation by remember { mutableStateOf(false) }
    var restoreConfirmation by remember { mutableStateOf(false) }
    var backupBusy by remember { mutableStateOf(false) }
    val backupScope = rememberCoroutineScope()

    fun setCounter(language: String, value: Int) {
        languageCounters = languageCounters + (language to value)
        preferences.edit().putInt("counter_$language", value).apply()
    }
    fun chooseCard(excludedId: Int?) {
        val (next, isNew) = selectScheduledCard(
            cards.filter { it.language !in excludedLanguages },
            languageWeights, languageCounters, excludedId
        )
        currentCard = next
        currentCardIsNew = isNew
        if (isNew && next != null) setCounter(next.language, 3)
    }

    var localeEntry by rememberSaveable {
        mutableStateOf("")
    }

    fun applyLanguageExclusions(next: Set<String>) {
        excludedLanguages = next
        preferences.edit().putStringSet("excluded_study_languages", next).apply()
        val (selected, isNew) = selectScheduledCard(
            cards.filter { it.language !in next }, languageWeights, languageCounters, null
        )
        currentCard = selected
        currentCardIsNew = isNew
        if (isNew && selected != null) setCounter(selected.language, 3)
        answer = ""
        submitted = false
        wasCorrect = null
        oldWeight = null
        newWeight = null
    }

    val exportLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.CreateDocument("text/csv")
        ) { uri ->

            if (uri != null) {

                val csvText =
                    buildExportCsv(cards)

                context.contentResolver
                    .openOutputStream(uri)
                    ?.bufferedWriter(Charsets.UTF_8)
                    ?.use { writer ->
                        writer.write("\uFEFF")
                        writer.write(csvText)
                    }
            }
        }
    val backupExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            // Take a consistent snapshot before doing file I/O off the UI thread.
            val snapshot = cards.map { it.copy() }
            val settings = preferences.all.toMap()
            backupBusy = true
            backupScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val output = context.contentResolver.openOutputStream(uri)
                            ?: error("Could not open backup destination")
                        output.use { writeFullBackup(it, snapshot, settings) }
                    }
                    importMessage = "Full backup exported: ${snapshot.size} cards and app settings."
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    importMessage = "Could not export the full backup."
                } finally {
                    backupBusy = false
                }
            }
        }
    }

    val backupRestoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            backupBusy = true
            backupScope.launch {
                try {
                    val restored = withContext(Dispatchers.IO) {
                        restoreFullBackup(context, uri)
                    }
                    cards = restored
                    excludedLanguages = preferences.getStringSet("excluded_study_languages", emptySet())!!.toSet()
                    languageWeights = cards.map { it.language }.distinct().associateWith {
                        preferences.getInt("language_weight_$it", 100)
                    }
                    languageCounters = cards.map { it.language }.distinct().associateWith {
                        preferences.getInt("counter_$it", 3)
                    }
                    answerFontSize = preferences.getInt("answer_font_size", 30).coerceIn(20, 42)
                    flagFolder = preferences.getString("flag_folder", null)?.takeIf { it.isNotBlank() }
                    flagRefresh++
                    localeRevision++
                    showLocaleEditor = false
                    currentCard = null
                    currentCardIsNew = false
                    answer = ""
                    submitted = false
                    wasCorrect = null
                    oldWeight = null
                    newWeight = null
                    localeEntry = ""
                    val folder = flagFolder
                    val needsFlagAccess = folder != null &&
                        context.contentResolver.persistedUriPermissions.none {
                            it.isReadPermission && it.uri.toString() == folder
                        }
                    importMessage = "Restored ${cards.size} cards and app settings." +
                        if (needsFlagAccess) " Select your flag folder again to grant access." else ""
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    importMessage = "Could not restore the full backup. Check the backup file and try again."
                } finally {
                    backupBusy = false
                }
            }
        }
    }

    var pendingImportReplace by remember { mutableStateOf(false) }
    val importLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument()
        ) { uri ->

            if (uri != null) {

                val temporaryFile =
                    File(
                        context.cacheDir,
                        "polyglot_import_temp.csv"
                    )

                val importedFile =
                    File(
                        context.filesDir,
                        "polyglot_vocabulary.csv"
                    )

                try {

                    context.contentResolver
                        .openInputStream(uri)
                        ?.use { input ->

                            temporaryFile
                                .outputStream()
                                .use { output ->
                                    input.copyTo(output)
                                }
                        }

                    if (temporaryFile.exists() && validateVocabularyCsv(temporaryFile)) {
                        val incoming = readVocabularyCsv(temporaryFile)
                        val replacing = pendingImportReplace
                        val hasInputHint = "InputHint" in parseCsvLine(
                            temporaryFile.bufferedReader(Charsets.UTF_8).use { it.readLine() }
                        ).map { it.removePrefix("\uFEFF").trim() }
                        val merge = if (replacing) null else mergeVocabularyCards(cards, incoming, hasInputHint)
                        if (replacing || (merge != null && (merge.added > 0 || merge.updated > 0))) {
                            val previousCard = currentCard
                            val combined = merge?.cards ?: incoming
                            val staged = File(context.filesDir, "polyglot_vocabulary.stage.csv")
                            staged.writeText(buildExportCsv(combined), Charsets.UTF_8)
                            if (replacing) {
                                clearCardState(context)
                                adoptImportedState(context, staged)
                            }
                            staged.copyTo(importedFile, overwrite = true)
                            staged.delete()
                            // Keep unchanged card objects on merge so an in-progress
                            // answer and subsequent weight updates reference the same card.
                            cards = if (replacing) loadCardsFromCsv(context) else combined
                            languageWeights = cards.map { it.language }.distinct().associateWith {
                                preferences.getInt("language_weight_$it", 100)
                            }
                            languageCounters = cards.map { it.language }.distinct().associateWith {
                                preferences.getInt("counter_$it", 3)
                            }

                            // Importing is not a study action. Keep the current card on
                            // an additive import; otherwise let the user start studying
                            // explicitly rather than introducing a card during import.
                            val retained = if (replacing) null else cards.firstOrNull {
                                it.id == previousCard?.id && it.active &&
                                    it.language !in excludedLanguages &&
                                    (languageWeights[it.language] ?: 100) > 0
                            }
                            currentCard = retained
                            if (retained == null || previousCard == null ||
                                retained.language != previousCard.language ||
                                retained.englishPrompt != previousCard.englishPrompt ||
                                retained.target != previousCard.target
                            ) {
                                if (retained == null) currentCardIsNew = false
                                answer = ""
                                submitted = false
                                wasCorrect = null
                                oldWeight = null
                                newWeight = null
                            }
                        }
                        importMessage = if (merge == null) "Replaced deck with ${cards.size} cards."
                            else "Added ${merge.added} cards; updated ${merge.updated}; unchanged ${merge.unchanged}."
                    } else {
                        importMessage = "Invalid vocabulary CSV. Existing cards were not changed."
                    }

                } finally {

                    temporaryFile.delete()
                }
            }
        }

    val preferencesExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            try {
                // Include effective defaults so the exported file can be edited
                // even for settings which have never been explicitly changed.
                val settings = mutableMapOf<String, Any?>()
                settings.putAll(preferences.all)
                for (language in availableLanguages) {
                    settings.putIfAbsent("counter_$language", languageCounters[language] ?: 3)
                    settings.putIfAbsent("language_weight_$language", languageWeights[language] ?: 100)
                }
                settings.putIfAbsent("excluded_study_languages", excludedLanguages)
                settings.putIfAbsent("answer_font_size", answerFontSize)
                settings.putIfAbsent("flag_folder", flagFolder ?: "")
                val json = encodeBackupPreferences(settings, pretty = true)
                val output = context.contentResolver.openOutputStream(uri)
                    ?: error("Could not open preferences destination")
                output.bufferedWriter(Charsets.UTF_8).use { it.write(json) }
                importMessage = "Preferences exported."
            } catch (_: Exception) {
                importMessage = "Could not export preferences."
            }
        }
    }

    val preferencesImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                val text = context.contentResolver.openInputStream(uri)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?.removePrefix("\uFEFF") ?: error("Could not open preferences")
                // Also accept the old Language,Weight CSV via this menu item.
                val patch: Map<String, Any> = if (text.trimStart().startsWith("{")) {
                    decodeBackupPreferences(text)
                } else {
                    val weights = parseLanguageWeightsCsv(text, emptyMap())
                        ?: error("Invalid preferences or language weights file")
                    weights.mapKeys { (language, _) -> "language_weight_$language" }
                }
                val previous = preferences.all.toMap()
                if (!replaceBackupPreferences(preferences, patch, replaceExisting = false)) {
                    check(replaceBackupPreferences(preferences, previous))
                    error("Could not save preferences")
                }

                // Refresh the live screen without drawing a new card or touching
                // individual card weights, timestamps or in-progress answers.
                excludedLanguages = preferences.getStringSet("excluded_study_languages", emptySet())!!.toSet()
                languageWeights = availableLanguages.associateWith {
                    preferences.getInt("language_weight_$it", 100)
                }
                languageCounters = availableLanguages.associateWith {
                    preferences.getInt("counter_$it", 3)
                }
                answerFontSize = preferences.getInt("answer_font_size", 30).coerceIn(20, 42)
                if ("flag_folder" in patch) {
                    flagFolder = preferences.getString("flag_folder", null)?.takeIf { it.isNotBlank() }
                    flagRefresh++
                }
                if (patch.keys.any { it.startsWith("keyboard_locale_") }) {
                    localeRevision++
                    localeEntry = ""
                    showLocaleEditor = false
                }
                val displayed = currentCard
                if (displayed != null &&
                    (displayed.language in excludedLanguages ||
                        (languageWeights[displayed.language] ?: 100) == 0)
                ) {
                    // The current language is no longer eligible. Wait for the
                    // user to start studying; importing must not reset counters.
                    currentCard = null
                    currentCardIsNew = false
                    showLocaleEditor = false
                    localeEntry = ""
                    answer = ""
                    submitted = false
                    wasCorrect = null
                    oldWeight = null
                    newWeight = null
                }
                val folder = flagFolder
                val needsFlagAccess = "flag_folder" in patch && folder != null &&
                    context.contentResolver.persistedUriPermissions.none {
                        it.isReadPermission && it.uri.toString() == folder
                    }
                importMessage = "Imported ${patch.size} preference entries. Card study history unchanged." +
                    if (needsFlagAccess) " Select your flag folder again to grant access." else ""
            } catch (_: Exception) {
                importMessage = "Could not import preferences. Check the file and try again."
            }
        }
    }

    if (restoreConfirmation) {
        AlertDialog(
            onDismissRequest = { restoreConfirmation = false },
            title = { Text("Restore full backup?") },
            text = { Text("This replaces the entire deck, study history and app settings with the backup. Export a full backup first if you want to keep your current state.") },
            confirmButton = { TextButton(onClick = {
                restoreConfirmation = false
                backupRestoreLauncher.launch(arrayOf("*/*"))
            }) { Text("RESTORE") } },
            dismissButton = { TextButton(onClick = { restoreConfirmation = false }) { Text("CANCEL") } }
        )
    }
    if (backupBusy) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Full backup") },
            text = { Text("Working with the backup file…") },
            confirmButton = {}
        )
    }
    if (replaceConfirmation) {
        AlertDialog(onDismissRequest = { replaceConfirmation = false },
            title = { Text("Replace entire deck?") },
            text = { Text("All existing cards and card study history will be replaced with the selected CSV. Language preferences will be kept.") },
            confirmButton = { TextButton(onClick = {
                replaceConfirmation = false
                pendingImportReplace = true
                importLauncher.launch(arrayOf("*/*"))
            }) { Text("REPLACE") } },
            dismissButton = { TextButton(onClick = { replaceConfirmation = false }) { Text("CANCEL") } })
    }
    if (clearConfirmation) {
        AlertDialog(onDismissRequest = { clearConfirmation = false },
            title = { Text("Clear entire deck?") },
            text = { Text("All cards and card study history will be deleted. Language preferences will be kept.") },
            confirmButton = { TextButton(onClick = {
                File(context.filesDir, "polyglot_vocabulary.csv").writeText(
                    "ID,Language,EnglishPrompt,Target,InputHint,PartOfSpeech,Weight,Active,LastShown\n"
                )
                clearCardState(context)
                cards = emptyList()
                currentCard = null
                languageCounters = emptyMap()
                currentCardIsNew = false
                answer = ""
                submitted = false
                wasCorrect = null
                oldWeight = null
                newWeight = null
                clearConfirmation = false
                importMessage = "Deck cleared."
            }) { Text("CLEAR") } },
            dismissButton = { TextButton(onClick = { clearConfirmation = false }) { Text("CANCEL") } })
    }
    if (importMessage != null) {
        AlertDialog(onDismissRequest = { importMessage = null },
            title = { Text("Data management") }, text = { Text(importMessage ?: "") },
            confirmButton = { TextButton(onClick = { importMessage = null }) { Text("OK") } })
    }

    // Whenever a new card appears, record when it was shown.
    LaunchedEffect(currentCard?.id) {
        currentCard?.let { card ->
            val now = System.currentTimeMillis()
            card.lastShown = now
            saveLastShown(context, card.id, now)
        }
    }

    if (showLanguagePicker) {
        AlertDialog(
            onDismissRequest = { showLanguagePicker = false },
            title = { Text("Study languages") },
            text = {
                Column {
                    Text("${availableLanguages.count { it !in excludedLanguages }} of ${availableLanguages.size} selected")
                    androidx.compose.foundation.layout.Row {
                        TextButton(onClick = { applyLanguageExclusions(emptySet()) }) { Text("ALL") }
                        TextButton(onClick = { applyLanguageExclusions(availableLanguages.toSet()) }) { Text("NONE") }
                    }
                    OutlinedTextField(
                        value = languageSearch,
                        onValueChange = { languageSearch = it },
                        label = { Text("Search languages") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Column(modifier = Modifier.height(320.dp).verticalScroll(rememberScrollState())) {
                        availableLanguages.filter { it.contains(languageSearch, ignoreCase = true) }
                            .forEach { language ->
                                androidx.compose.foundation.layout.Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(
                                        checked = language !in excludedLanguages,
                                        onCheckedChange = { checked ->
                                            applyLanguageExclusions(
                                                if (checked) excludedLanguages - language
                                                else excludedLanguages + language
                                            )
                                        }
                                    )
                                    Text(language)
                                }
                            }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showLanguagePicker = false }) { Text("DONE") } }
        )
    }

    @Composable
    fun StudyMenu() {
        Box {
            IconButton(
                onClick = {
                    menuPage = "main"
                    menuExpanded = true
                },
                modifier = Modifier.size(56.dp).background(MaterialTheme.colorScheme.secondary)
            ) {
                Text("⋮", fontSize = 28.sp, color = MaterialTheme.colorScheme.onSecondary)
            }
            DropdownMenu(expanded = menuExpanded, onDismissRequest = {
                menuExpanded = false
                menuPage = "main"
            }) {
                when (menuPage) {
                    "data" -> {
                        DropdownMenuItem(text = { Text("‹ Back") }, onClick = { menuPage = "main" })
                        DropdownMenuItem(text = { Text("Export deck") }, onClick = {
                            menuExpanded = false
                            exportLauncher.launch("polyglot_export.csv")
                        })
                        DropdownMenuItem(text = { Text("Replace deck") }, onClick = {
                            menuExpanded = false
                            replaceConfirmation = true
                        })
                        DropdownMenuItem(text = { Text("Clear deck") }, onClick = {
                            menuExpanded = false
                            clearConfirmation = true
                        })
                        DropdownMenuItem(text = { Text("Export full backup") }, onClick = {
                            menuExpanded = false
                            backupExportLauncher.launch("polyglot_backup.zip")
                        })
                        DropdownMenuItem(text = { Text("Restore full backup") }, onClick = {
                            menuExpanded = false
                            restoreConfirmation = true
                        })
                    }
                    "settings" -> {
                        DropdownMenuItem(text = { Text("‹ Back") }, onClick = { menuPage = "main" })
                        DropdownMenuItem(text = { Text("Export preferences") }, onClick = {
                            menuExpanded = false
                            preferencesExportLauncher.launch("preferences.json")
                        })
                        DropdownMenuItem(text = { Text("Import preferences") }, onClick = {
                            menuExpanded = false
                            preferencesImportLauncher.launch(arrayOf("*/*"))
                        })
                        DropdownMenuItem(text = { Text("Select flag folder") }, onClick = {
                            menuExpanded = false
                            flagFolderLauncher.launch(null)
                        })
                    }
                    else -> {
                        DropdownMenuItem(text = { Text("Study languages") }, onClick = {
                            menuExpanded = false
                            showLanguagePicker = true
                        })
                        DropdownMenuItem(
                            text = { Text("Change keyboard locale") },
                            enabled = currentCard != null,
                            onClick = {
                                menuExpanded = false
                                currentCard?.let { card ->
                                    localeEntry = preferences.getString("keyboard_locale_${card.language}", "") ?: ""
                                    showLocaleEditor = true
                                }
                            }
                        )
                        DropdownMenuItem(text = { Text("Import / update cards") }, onClick = {
                            menuExpanded = false
                            pendingImportReplace = false
                            importLauncher.launch(arrayOf("*/*"))
                        })
                        DropdownMenuItem(text = { Text("Data management ›") }, onClick = { menuPage = "data" })
                        DropdownMenuItem(text = { Text("Settings ›") }, onClick = { menuPage = "settings" })
                    }
                }
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize()
    ) { innerPadding ->

        if (currentCard == null) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    StudyMenu()
                }
                if (cards.any {
                        it.active && it.language !in excludedLanguages &&
                            (languageWeights[it.language] ?: 100) > 0
                    }) {
                    Button(onClick = { chooseCard(null) }) { Text("START STUDYING") }
                } else {
                    Text("No cards available in the selected languages.")
                }

            }

            return@Scaffold
        }

        val card = currentCard!!
        var artwork by remember(flagFolder, flagRefresh, card.language) {
            mutableStateOf(flagCache[card.language])
        }
        LaunchedEffect(flagFolder, flagRefresh, card.language) {
            val folder = flagFolder
            if (folder != null && !flagCache.containsKey(card.language)) {
                val loaded = withContext(Dispatchers.IO) {
                    loadFlagArtwork(context, Uri.parse(folder), card.language)
                }
                flagCache[card.language] = loaded
                artwork = loaded
            }
        }

        var localeCode by remember(card.language, localeRevision) {
            mutableStateOf(
                preferences.getString(
                    "keyboard_locale_${card.language}",
                    null
                )
            )
        }

        if (localeCode == null || showLocaleEditor) {

            val requiredLocale = localeCode == null
            AlertDialog(
                onDismissRequest = {
                    if (!requiredLocale) {
                        showLocaleEditor = false
                        localeEntry = ""
                    }
                },
                title = {
                    Text("Keyboard for ${card.language}")
                },
                text = {
                    Column {
                        Text(
                            "Enter the keyboard locale code for ${card.language}."
                        )

                        Spacer(
                            modifier = Modifier.height(16.dp)
                        )

                        OutlinedTextField(
                            value = localeEntry,
                            onValueChange = {
                                localeEntry = it
                            },
                            label = {
                                Text("Locale code")
                            },
                            singleLine = true
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {

                            val code = localeEntry.trim()

                            if (code.isNotEmpty()) {

                                preferences
                                    .edit()
                                    .putString(
                                        "keyboard_locale_${card.language}",
                                        code
                                    )
                                    .apply()

                                localeCode = code
                                localeEntry = ""
                                showLocaleEditor = false
                            }
                        }
                    ) {
                        Text("SAVE")
                    }
                },
                dismissButton = {
                    if (!requiredLocale) {
                        TextButton(onClick = {
                            showLocaleEditor = false
                            localeEntry = ""
                        }) { Text("CANCEL") }
                    }
                }
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Top
            ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                artwork?.let { FlagArtworkView(it) }
                Box(
                    modifier = Modifier.weight(1f).height(56.dp)
                        .background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center
                ) {
                Text(
                    text = card.language.uppercase(),
                    fontSize = if (artwork != null && card.language.length > 12) 16.sp else 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp)
                )
                }
                StudyMenu()
            }
            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "#${card.id % 100000}",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "○ ${"%,d".format(cards.count { it.active && it.language == card.language && it.lastShown == null })}",
                    fontSize = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "● ${"%,d".format(cards.count { it.active && it.language == card.language && it.lastShown != null })}",
                    fontSize = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = if (currentCardIsNew) "NEW" else "${languageCounters[card.language] ?: 3}",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Spacer(
                modifier = Modifier.height(28.dp)
            )

            Text(
                text = card.englishPrompt,
                fontSize = 32.sp,
                lineHeight = 38.sp,
                fontWeight = FontWeight.Bold
            )

            Spacer(
                modifier = Modifier.height(32.dp)
            )

            OutlinedTextField(
                value = answer,
                onValueChange = {
                    answer = it
                },
                label = {
                    Text("Translation")
                },
                singleLine = false,
                minLines = 2,
                maxLines = 5,
                enabled = !submitted,
                keyboardOptions = if (localeCode != null) {
                    KeyboardOptions(
                        hintLocales = LocaleList(
                            Locale(localeCode!!)
                        )
                    )
                } else {
                    KeyboardOptions.Default
                },
                modifier = Modifier.fillMaxWidth()
            )

                if (!submitted) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = {
                        val correct =
                            normalizeForComparison(answer) ==
                                    normalizeForComparison(card.target)

                        val before = card.weight

                        val after =
                            if (correct) {
                                (before * 0.75)
                                    .roundToInt()
                                    .coerceAtLeast(2)
                            } else {
                                (before * 2)
                                    .coerceAtMost(3200)
                            }

                        card.weight = after

                        saveWeight(
                            context = context,
                            id = card.id,
                            weight = after
                        )

                        if (!currentCardIsNew) {
                            val old = languageCounters[card.language] ?: 3
                            setCounter(card.language, if (correct) (old - 1).coerceAtLeast(0) else old + 1)
                        }

                        wasCorrect = correct
                        oldWeight = before
                        newWeight = after
                        submitted = true
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("SUBMIT") }                }
                if (submitted) {
                    Spacer(modifier = Modifier.height(16.dp))
                    SelectionContainer {
                        Text(
                            text = card.target,
                            fontSize = answerFontSize.sp,
                            lineHeight = (answerFontSize * 1.5f).sp,
                            fontWeight = FontWeight.Medium,
                            color = if (wasCorrect == true) Color(0xFF21613C) else Color(0xFF78343D),
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            // A fixed action area keeps NEXT reachable even for long answers.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (submitted) {
                    if (card.inputHint.isNotBlank()) {
                        Text(
                            text = "[${card.inputHint}]",
                            fontSize = 18.sp,
                            lineHeight = 26.sp,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    Text(text = "$oldWeight → $newWeight", fontSize = 20.sp)
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("Polyglot translation", card.target))
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("COPY") }
                    Button(
                        onClick = {
                        val previousId = card.id

                        answer = ""
                        submitted = false
                        wasCorrect = null
                        oldWeight = null
                        newWeight = null

                        chooseCard(previousId)
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("NEXT") }
                    }
                }
            }
        }
    }
}

/*
 * Exact matching, except:
 *
 * 1. Leading/trailing spaces are ignored.
 * 2. Unicode is normalized so visually identical accented
 *    characters aren't rejected because they were encoded differently.
 *
 * Case remains significant.
 * Diacritics remain significant.
 */
fun normalizeForComparison(text: String): String {
    return Normalizer.normalize(
        text.trim(),
        Normalizer.Form.NFC
    )
}


/*
 * Weighted random selection.
 *
 * A card of weight 200 is twice as likely to be chosen
 * as a card of weight 100.
 *
 * excludedId is omitted from ONE draw only.
 */
fun weightedRandomCard(
    cards: List<VocabCard>,
    excludedId: Int?
): VocabCard? {

    val eligibleCards =
        cards.filter {
            it.active &&
                    it.lastShown != null &&
                    it.id != excludedId
        }

    if (eligibleCards.isEmpty()) {
        return null
    }

    val totalWeight =
        eligibleCards.sumOf {
            it.weight.toLong()
        }

    var draw =
        Random.nextLong(totalWeight)

    for (card in eligibleCards) {

        if (draw < card.weight) {
            return card
        }

        draw -= card.weight
    }

    // Should never normally be needed.
    return eligibleCards.last()
}

/*
 * Loads the bundled seed CSV.
 *
 * Existing saved weights on the phone override
 * the original CSV weight of 100.
 */
fun loadCardsFromCsv(
    context: Context
): List<VocabCard> {

    val preferences =
        context.getSharedPreferences(
            "polyglot_state",
            Context.MODE_PRIVATE
        )

    val importedFile =
        File(
            context.filesDir,
            "polyglot_vocabulary.csv"
        )

    val lines =
        if (importedFile.exists()) {

            importedFile
                .bufferedReader(Charsets.UTF_8)
                .readLines()

        } else {

            context.assets
                .open("multilanguage_vocab_v1.csv")
                .bufferedReader(Charsets.UTF_8)
                .readLines()
        }

    if (lines.isEmpty()) {
        return emptyList()
    }

    val header =
        parseCsvLine(lines.first())
            .map {
                it.removePrefix("\uFEFF")
            }

    val idIndex =
        header.indexOf("ID")

    val languageIndex =
        header.indexOf("Language")

    val promptIndex =
        header.indexOf("EnglishPrompt")

    val targetIndex =
        header.indexOf("Target")

    val inputHintIndex =
        header.indexOf("InputHint")

    val partOfSpeechIndex =
        header.indexOf("PartOfSpeech")

    val weightIndex =
        header.indexOf("Weight")

    val activeIndex =
        header.indexOf("Active")

    val lastShownIndex =
        header.indexOf("LastShown")

    val cards =
        mutableListOf<VocabCard>()

    for (line in lines.drop(1)) {

        if (line.isBlank()) {
            continue
        }

        val fields =
            parseCsvLine(line)

        try {

            val id =
                fields[idIndex].toInt()

            val csvWeight =
                fields[weightIndex]
                    .toIntOrNull()
                    ?.coerceIn(2, 3200)
                    ?: 100

            val savedWeight =
                preferences.getInt(
                    "weight_$id",
                    csvWeight
                )
                    .coerceIn(2, 3200)

            val active =
                fields[activeIndex]
                    .equals(
                        "TRUE",
                        ignoreCase = true
                    )

            val csvLastShown =
                if (
                    lastShownIndex >= 0 &&
                    lastShownIndex < fields.size &&
                    fields[lastShownIndex].isNotBlank()
                ) {
                    try {
                        Instant.parse(
                            fields[lastShownIndex]
                        ).toEpochMilli()
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }

            val savedLastShown =
                if (
                    preferences.contains(
                        "lastShown_$id"
                    )
                ) {
                    preferences.getLong(
                        "lastShown_$id",
                        0L
                    )
                } else {
                    csvLastShown
                }

            cards.add(
                VocabCard(
                    id = id,
                    language =
                        fields[languageIndex],
                    englishPrompt =
                        fields[promptIndex],
                    target =
                        fields[targetIndex],
                    inputHint =
                        if (inputHintIndex >= 0 && inputHintIndex < fields.size) {
                            fields[inputHintIndex]
                        } else {
                            ""
                        },
                    partOfSpeech =
                        fields[partOfSpeechIndex],
                    weight =
                        savedWeight,
                    active =
                        active,
                    lastShown =
                        savedLastShown
                )
            )

        } catch (_: Exception) {
            // For now, malformed rows are skipped.
            // Later the importer will report them explicitly.
        }
    }

    return cards
}

fun selectScheduledCard(
    cards: List<VocabCard>,
    languageWeights: Map<String, Int>,
    counters: Map<String, Int>,
    excludedId: Int?
): Pair<VocabCard?, Boolean> {
    val active = cards.filter { it.active }
    val languages = active.map { it.language }.distinct().filter { (languageWeights[it] ?: 100) > 0 }
    if (languages.isEmpty()) return Pair(null, false)
    val total = languages.sumOf { (languageWeights[it] ?: 100).toLong() }
    var draw = Random.nextLong(total)
    var chosen = languages.last()
    for (language in languages) {
        val weight = (languageWeights[language] ?: 100).toLong()
        if (draw < weight) { chosen = language; break }
        draw -= weight
    }
    val pool = active.filter { it.language == chosen }
    val unseen = pool.firstOrNull { it.lastShown == null }
    val reviews = pool.filter { it.lastShown != null }
    if (unseen != null && ((counters[chosen] ?: 3) <= 0 || reviews.isEmpty()))
        return Pair(unseen, true)
    return Pair(weightedRandomCard(reviews, excludedId)
        ?: weightedRandomCard(reviews, null), false)
}

fun parseLanguageWeightsCsv(csv: String, current: Map<String, Int>): Map<String, Int>? {
    val lines = csv.lines().filter { it.isNotBlank() }
    if (lines.isEmpty()) return null
    if (parseCsvLine(lines.first()).map { it.removePrefix("\uFEFF").trim() } != listOf("Language", "Weight")) return null
    val result = current.toMutableMap()
    for (line in lines.drop(1)) {
        val fields = parseCsvLine(line)
        if (fields.size != 2) return null
        val language = fields[0].trim()
        val weight = fields[1].trim().toIntOrNull() ?: return null
        if (language.isEmpty() || weight !in 0..100000) return null
        result[language] = weight
    }
    return result
}

data class VocabularyMergeResult(
    val cards: List<VocabCard>,
    val added: Int,
    val updated: Int,
    val unchanged: Int
)

/** Merge curriculum content by ID without importing state for existing cards. */
fun mergeVocabularyCards(
    existing: List<VocabCard>,
    incoming: List<VocabCard>,
    hasInputHint: Boolean
): VocabularyMergeResult {
    // LinkedHashMap preserves the existing deck order and appends new IDs
    // in incoming order, which matters for sequential card introductions.
    val byId = existing.associateByTo(LinkedHashMap<Int, VocabCard>()) { it.id }
    var added = 0
    var updated = 0
    var unchanged = 0
    for (card in incoming) {
        val old = byId[card.id]
        if (old == null) {
            byId[card.id] = card
            added++
        } else {
            val revised = old.copy(
                language = card.language,
                englishPrompt = card.englishPrompt,
                target = card.target,
                inputHint = if (hasInputHint) card.inputHint else old.inputHint,
                partOfSpeech = card.partOfSpeech
            )
            if (revised != old) {
                byId[card.id] = revised
                updated++
            } else {
                unchanged++
            }
        }
    }
    return VocabularyMergeResult(byId.values.toList(), added, updated, unchanged)
}

fun readVocabularyCsv(file: File): List<VocabCard> {
    val lines = file.readLines(Charsets.UTF_8)
    val header = parseCsvLine(lines.first()).map { it.removePrefix("\uFEFF").trim() }
    fun index(name: String) = header.indexOf(name)
    return lines.drop(1).filter { it.isNotBlank() }.map { line ->
        val fields = parseCsvLine(line)
        fun value(name: String): String {
            val i = index(name)
            return if (i >= 0) fields[i] else ""
        }
        VocabCard(
            id = value("ID").toInt(),
            language = value("Language"),
            englishPrompt = value("EnglishPrompt"),
            target = value("Target"),
            inputHint = value("InputHint"),
            partOfSpeech = value("PartOfSpeech"),
            weight = if (index("Weight") >= 0) value("Weight").toInt() else 100,
            active = if (index("Active") >= 0) value("Active").equals("TRUE", ignoreCase = true) else true,
            lastShown = value("LastShown").takeIf { it.isNotBlank() }
                ?.let { Instant.parse(it).toEpochMilli() }
        )
    }
}

fun validateVocabularyCsv(file: File, fullBackup: Boolean = false): Boolean {
    val lines = file.readLines(Charsets.UTF_8)
    if (lines.isEmpty() || (!fullBackup && lines.size < 2)) return false
    val header = parseCsvLine(lines.first()).map { it.removePrefix("\uFEFF").trim() }
    val mandatory = listOf("ID", "Language", "EnglishPrompt", "Target", "PartOfSpeech")
    val allowed = listOf(
        listOf("ID", "Language", "EnglishPrompt", "Target", "PartOfSpeech"),
        listOf("ID", "Language", "EnglishPrompt", "Target", "InputHint", "PartOfSpeech"),
        listOf("ID", "Language", "EnglishPrompt", "Target", "PartOfSpeech", "Weight", "Active", "LastShown"),
        listOf("ID", "Language", "EnglishPrompt", "Target", "InputHint", "PartOfSpeech", "Weight", "Active", "LastShown")
    )
    if (header !in allowed || (fullBackup && header != allowed.last())) return false
    val ids = mutableSetOf<Int>()
    val prompts = mutableSetOf<Pair<String, String>>()
    fun field(fields: List<String>, name: String) = fields[header.indexOf(name)]
    for (line in lines.drop(1)) {
        if (line.isBlank()) continue
        val fields = parseCsvLine(line)
        if (fields.size != header.size) return false
        val id = field(fields, "ID").toIntOrNull() ?: return false
        if (id <= 0 || !ids.add(id)) return false
        val language = field(fields, "Language").trim()
        val prompt = field(fields, "EnglishPrompt").trim()
        val target = field(fields, "Target").trim()
        if (language.isEmpty() || prompt.isEmpty() || target.isEmpty()) return false
        // Older additive imports can already have duplicate prompts across
        // batches. A full backup must restore that existing deck faithfully.
        if (!fullBackup && !prompts.add(language to prompt)) return false
        if ("Weight" in header) {
            val weight = field(fields, "Weight").toIntOrNull() ?: return false
            if (weight !in 2..3200) return false
        }
        if ("Active" in header) {
            if (field(fields, "Active").uppercase() !in listOf("TRUE", "FALSE")) return false
        }
        if ("LastShown" in header && field(fields, "LastShown").isNotBlank()) {
            try { Instant.parse(field(fields, "LastShown")) }
            catch (_: Exception) { return false }
        }
    }
    return true
}
fun adoptImportedState(
    context: Context,
    file: File
) {
    val lines =
        file.bufferedReader(Charsets.UTF_8)
            .readLines()

    if (lines.isEmpty()) {
        return
    }

    val header =
        parseCsvLine(lines.first())
            .map {
                it.removePrefix("\uFEFF")
            }

    val idIndex =
        header.indexOf("ID")

    val weightIndex =
        header.indexOf("Weight")

    val lastShownIndex =
        header.indexOf("LastShown")

    if (
        idIndex < 0 ||
        weightIndex < 0 ||
        lastShownIndex < 0
    ) {
        return
    }

    val preferences =
        context.getSharedPreferences(
            "polyglot_state",
            Context.MODE_PRIVATE
        )

    val editor =
        preferences.edit()

    for (line in lines.drop(1)) {

        if (line.isBlank()) {
            continue
        }

        val fields =
            parseCsvLine(line)

        try {

            val id =
                fields[idIndex].toInt()

            val weight =
                fields[weightIndex]
                    .toInt()
                    .coerceIn(2, 3200)

            editor.putInt(
                "weight_$id",
                weight
            )

            if (
                lastShownIndex < fields.size &&
                fields[lastShownIndex].isNotBlank()
            ) {

                val time =
                    Instant.parse(
                        fields[lastShownIndex]
                    ).toEpochMilli()

                editor.putLong(
                    "lastShown_$id",
                    time
                )

            } else {

                editor.remove(
                    "lastShown_$id"
                )
            }

        } catch (_: Exception) {
            // Ignore malformed rows for now.
        }
    }

    editor.apply()
}

/*
 * Small CSV parser that supports:
 *
 * commas inside quoted fields
 * escaped quotation marks
 *
 * Example:
 *
 * "to leave, abandon",laisser
 */
fun parseCsvLine(line: String): List<String> {

    val fields =
        mutableListOf<String>()

    val current =
        StringBuilder()

    var insideQuotes = false
    var i = 0

    while (i < line.length) {

        val character =
            line[i]

        when {

            character == '"' -> {

                if (
                    insideQuotes &&
                    i + 1 < line.length &&
                    line[i + 1] == '"'
                ) {
                    current.append('"')
                    i++
                } else {
                    insideQuotes =
                        !insideQuotes
                }
            }

            character == ',' &&
                    !insideQuotes -> {

                fields.add(
                    current.toString()
                )

                current.clear()
            }

            else -> {
                current.append(character)
            }
        }

        i++
    }

    fields.add(
        current.toString()
    )

    return fields
}

fun clearCardState(context: Context) {

    val preferences =
        context.getSharedPreferences(
            "polyglot_state",
            Context.MODE_PRIVATE
        )

    val editor = preferences.edit()

    for (key in preferences.all.keys) {

        if (
            key.startsWith("weight_") ||
            key.startsWith("lastShown_")
        ) {
            editor.remove(key)
        }
    }

    editor.apply()
}

fun saveWeight(
    context: Context,
    id: Int,
    weight: Int
) {

    context
        .getSharedPreferences(
            "polyglot_state",
            Context.MODE_PRIVATE
        )
        .edit()
        .putInt(
            "weight_$id",
            weight
        )
        .apply()
}

fun saveLastShown(
    context: Context,
    id: Int,
    time: Long
) {

    context
        .getSharedPreferences(
            "polyglot_state",
            Context.MODE_PRIVATE
        )
        .edit()
        .putLong(
            "lastShown_$id",
            time
        )
        .apply()
}

private const val BACKUP_FORMAT = "polyglot-full-backup"
private const val BACKUP_VERSION = 1

// Card weights and timestamps are already represented in deck.csv. Store all
// other persisted preferences, including counters for languages not in the deck.
private fun isCardStatePreference(key: String): Boolean =
    key.startsWith("weight_") || key.startsWith("lastShown_")

private fun encodeBackupPreferences(settings: Map<String, *>, pretty: Boolean = false): String {
    val entries = JSONObject()
    for ((key, value) in settings.entries
        .filterNot { isCardStatePreference(it.key) }.sortedBy { it.key }
    ) {
        val entry = JSONObject()
        when (value) {
            is Int -> entry.put("type", "int").put("value", value.toString())
            is Long -> entry.put("type", "long").put("value", value.toString())
            is Float -> entry.put("type", "float").put("value", value.toString())
            is Boolean -> entry.put("type", "boolean").put("value", value)
            is String -> entry.put("type", "string").put("value", value)
            is Set<*> -> entry.put("type", "stringSet")
                .put("value", JSONArray(value.map { it as String }.sorted()))
            else -> error("Unsupported preference type")
        }
        entries.put(key, entry)
    }
    val document = JSONObject()
        .put("format", BACKUP_FORMAT)
        .put("version", BACKUP_VERSION)
        .put("preferences", entries)
    return if (pretty) document.toString(2) else document.toString()
}

private fun decodeBackupPreferences(text: String): Map<String, Any> {
    val root = JSONObject(text)
    require(root.getString("format") == BACKUP_FORMAT)
    require(root.getInt("version") == BACKUP_VERSION)
    val entries = root.getJSONObject("preferences")
    val result = linkedMapOf<String, Any>()
    val keys = entries.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        require(!isCardStatePreference(key))
        val entry = entries.getJSONObject(key)
        val value: Any = when (entry.getString("type")) {
            "int" -> entry.getString("value").toInt()
            "long" -> entry.getString("value").toLong()
            "float" -> entry.getString("value").toFloat()
            "boolean" -> entry.get("value") as Boolean
            "string" -> entry.get("value") as String
            "stringSet" -> {
                val array = entry.getJSONArray("value")
                (0 until array.length()).map { array.get(it) as String }.toSet()
            }
            else -> error("Unknown preference type")
        }
        // Reject malformed types for settings the app reads directly.
        when {
            key.startsWith("counter_") -> require(value is Int && value >= 0)
            key.startsWith("language_weight_") -> require(value is Int && value in 0..100000)
            key.startsWith("keyboard_locale_") -> require(value is String && value.isNotBlank())
            key == "excluded_study_languages" -> require(value is Set<*>)
            key == "answer_font_size" -> require(value is Int && value in 20..42)
            key == "flag_folder" -> require(value is String)
        }
        result[key] = value
    }
    return result
}

private fun replaceBackupPreferences(
    preferences: SharedPreferences,
    settings: Map<String, *>,
    replaceExisting: Boolean = true
): Boolean {
    val editor = preferences.edit()
    if (replaceExisting) editor.clear()
    for ((key, value) in settings) {
        when (value) {
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is String -> editor.putString(key, value)
            is Set<*> -> editor.putStringSet(key, value.map { it as String }.toSet())
            else -> error("Unsupported preference type")
        }
    }
    return editor.commit()
}

private fun writeFullBackup(
    output: OutputStream,
    cards: List<VocabCard>,
    settings: Map<String, *>
) {
    ZipOutputStream(output.buffered()).use { zip ->
        zip.putNextEntry(ZipEntry("deck.csv"))
        val writer = zip.bufferedWriter(Charsets.UTF_8)
        writeDeckCsv(writer, cards)
        writer.flush()
        // Do not close the writer: that would close the ZIP stream.
        zip.closeEntry()
        zip.putNextEntry(ZipEntry("preferences.json"))
        zip.write(encodeBackupPreferences(settings).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }
}

private fun copyBackupEntry(input: InputStream, output: OutputStream, maximumBytes: Long) {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        total += count
        require(total <= maximumBytes) { "Backup entry too large" }
        output.write(buffer, 0, count)
    }
}

private fun restoreFullBackup(context: Context, uri: Uri): List<VocabCard> {
    val preferences = context.getSharedPreferences("polyglot_state", Context.MODE_PRIVATE)
    val vocabularyFile = File(context.filesDir, "polyglot_vocabulary.csv")
    val stagedDeck = File.createTempFile("polyglot_restore_", ".csv", context.filesDir)
    val stagedSettings = File.createTempFile("polyglot_restore_", ".json", context.cacheDir)
    try {
        val entries = mutableSetOf<String>()
        val input = context.contentResolver.openInputStream(uri)
            ?: error("Could not open backup")
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(!entry.isDirectory && entries.add(entry.name))
                when (entry.name) {
                    "deck.csv" -> stagedDeck.outputStream().use {
                        copyBackupEntry(zip, it, 1024L * 1024 * 1024)
                    }
                    "preferences.json" -> stagedSettings.outputStream().use {
                        copyBackupEntry(zip, it, 64L * 1024 * 1024)
                    }
                    else -> error("Unrecognized backup entry")
                }
                zip.closeEntry()
            }
        }
        require(entries == setOf("deck.csv", "preferences.json"))
        require(validateVocabularyCsv(stagedDeck, fullBackup = true))
        val restoredCards = readVocabularyCsv(stagedDeck)
        val restoredSettings = decodeBackupPreferences(stagedSettings.readText(Charsets.UTF_8))

        // Fully parse and validate both files before replacing anything. Restore
        // the old settings if committing the preferences or moving the deck fails.
        val previousSettings = preferences.all.toMap()
        try {
            check(replaceBackupPreferences(preferences, restoredSettings))
            Files.move(
                stagedDeck.toPath(), vocabularyFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
            )
        } catch (e: Exception) {
            check(replaceBackupPreferences(preferences, previousSettings)) {
                "Could not roll back the app settings"
            }
            throw e
        }
        return restoredCards
    } finally {
        stagedDeck.delete()
        stagedSettings.delete()
    }
}

fun buildExportCsv(cards: List<VocabCard>): String = buildString {
    writeDeckCsv(this, cards)
}

private fun writeDeckCsv(output: Appendable, cards: List<VocabCard>) {
    output.append("ID,Language,EnglishPrompt,Target,InputHint,PartOfSpeech,Weight,Active,LastShown\n")
    for (card in cards) {
        val row = listOf(
            card.id.toString(),
            card.language,
            card.englishPrompt,
            card.target,
            card.inputHint,
            card.partOfSpeech,
            card.weight.toString(),
            if (card.active) "TRUE" else "FALSE",
            card.lastShown?.let { Instant.ofEpochMilli(it).toString() } ?: ""
        )
        output.append(row.joinToString(",") { escapeCsvField(it) })
        output.append('\n')
    }
}

fun escapeCsvField(
    value: String
): String {

    val needsQuotes =
        value.contains(",") ||
                value.contains("\"") ||
                value.contains("\n") ||
                value.contains("\r")

    val escaped =
        value.replace(
            "\"",
            "\"\""
        )

    return if (needsQuotes) {
        "\"$escaped\""
    } else {
        escaped
    }
}
