package com.docutility.pro

import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import com.docutility.pro.monetization.AdsConsentManager
import com.docutility.pro.monetization.AdManager
import com.docutility.pro.monetization.BillingManager
import com.docutility.pro.util.AutoDocumentCropper
import com.docutility.pro.util.ScanAppearance
import com.docutility.pro.util.PdfProcessor
import com.docutility.pro.util.DocumentStorage
import com.docutility.pro.util.OfficePdfConverter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.RequestConfiguration
import kotlinx.coroutines.launch
import java.io.File

// DocUtils Pro targets adult users (18+) as declared in Google Play.
// This is a product audience designation, not an age-verification mechanism.
class MainActivity : ComponentActivity() {
    private lateinit var billingManager: BillingManager
    private lateinit var adManager: AdManager
    private lateinit var consentManager: AdsConsentManager
    private var adsInitialized = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        billingManager = BillingManager(this)
        adManager = AdManager(this)
        consentManager = AdsConsentManager(this) {
            if (consentManager.canRequestAds.value && !adsInitialized) {
                adsInitialized = true
                MobileAds.setRequestConfiguration(
                    RequestConfiguration.Builder()
                        .setMaxAdContentRating(RequestConfiguration.MAX_AD_CONTENT_RATING_G)
                        .build()
                )
                MobileAds.initialize(this) {}
                adManager.loadInterstitial()
            }
        }
        consentManager.refresh()

        setContent {
            val isProUser by billingManager.isProUser.collectAsState()
            val purchaseAvailable by billingManager.purchaseAvailable.collectAsState()
            val adsAllowed by consentManager.canRequestAds.collectAsState()
            val privacyOptionsRequired by consentManager.privacyOptionsRequired.collectAsState()
            val interstitialStatus by adManager.status.collectAsState()
            MainScreen(
                isProUser = isProUser,
                purchaseAvailable = purchaseAvailable,
                adsAllowed = adsAllowed,
                privacyOptionsRequired = privacyOptionsRequired,
                interstitialStatus = interstitialStatus,
                showPurchaseControls = true,
                onPrivacyOptions = { consentManager.showPrivacyOptions() },
                onRestorePurchases = {
                    billingManager.refreshPurchases()
                    Toast.makeText(this, "Checking your Google Play purchases", Toast.LENGTH_SHORT).show()
                },
                onBuyPro = { billingManager.launchPurchaseFlow(this) },
                onShowAd = { onDismissed ->
                    if (isProUser || !consentManager.canRequestAds.value) onDismissed()
                    else adManager.afterCompletedAction(this, onDismissed)
                }
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (::billingManager.isInitialized) billingManager.refreshPurchases()
    }

    override fun onDestroy() {
        if (::billingManager.isInitialized) billingManager.close()
        super.onDestroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    isProUser: Boolean,
    purchaseAvailable: Boolean,
    adsAllowed: Boolean,
    privacyOptionsRequired: Boolean,
    interstitialStatus: String,
    showPurchaseControls: Boolean,
    onPrivacyOptions: () -> Unit,
    onRestorePurchases: () -> Unit,
    onBuyPro: () -> Unit,
    onShowAd: (() -> Unit) -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var selectedUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var previewUri by remember { mutableStateOf<Uri?>(null) }
    var moreMenuExpanded by remember { mutableStateOf(false) }
    // Local-only diagnostic state: never record ad IDs or device identifiers.
    var bannerStatus by remember { mutableStateOf("Not requested") }
    var bannerErrorCode by remember { mutableStateOf<Int?>(null) }
    var bannerRetry by remember { mutableIntStateOf(0) }
    var showAdDiagnostics by remember { mutableStateOf(false) }

    var cropUri by remember { mutableStateOf<Uri?>(null) }
    var autoCropInProgress by remember { mutableStateOf(false) }
    var autoCropOriginals by remember { mutableStateOf<Map<Uri, Uri>>(emptyMap()) }
    var autoCroppedUris by remember { mutableStateOf<Set<Uri>>(emptySet()) }
    var savedViewerItem by remember { mutableStateOf<DocumentStorage.SavedItem?>(null) }
    var isProcessing by remember { mutableStateOf(false) }
    var latestPdf by remember { mutableStateOf<File?>(null) }
    var latestSavedPdfUri by remember { mutableStateOf<Uri?>(null) }
    var recentFiles by remember { mutableStateOf(runCatching { DocumentStorage.recentFiles(context, 500) }.getOrDefault(emptyList())) }
    val exportedPdfPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) {
            coroutineScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val directory = File(context.cacheDir, "pdf_import_" + System.nanoTime()).apply { mkdirs() }
                        try {
                            val selectedName = context.contentResolver.query(
                                picked, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
                            )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                            val safeName = (selectedName ?: "Exported.pdf")
                                .replace(Regex("[^A-Za-z0-9._ -]"), "_").take(100)
                            val outputName = if (safeName.endsWith(".pdf", true)) safeName else "Exported.pdf"
                            val temp = File(directory, outputName)
                            context.contentResolver.openInputStream(picked)?.use { input ->
                                temp.outputStream().use { output -> input.copyTo(output) }
                            } ?: error("Cannot read the selected PDF")
                            require(temp.length() >= 5) { "Selected PDF is empty" }
                            temp.inputStream().use { stream ->
                                val signature = ByteArray(5)
                                require(stream.read(signature) == 5 && signature.contentEquals("%PDF-".toByteArray(Charsets.US_ASCII))) {
                                    "Selected document is not a PDF"
                                }
                            }
                            DocumentStorage.savePdf(context, temp)
                        } finally {
                            directory.deleteRecursively()
                        }
                    }
                }
                result.onSuccess { saved ->
                    recentFiles = runCatching { DocumentStorage.recentFiles(context, 500) }.getOrDefault(recentFiles)
                    savedViewerItem = recentFiles.firstOrNull { it.uri == saved }
                        ?: DocumentStorage.SavedItem(saved, "Imported.pdf", true)
                    Toast.makeText(context, "Exported PDF saved in DocUtils Pro", Toast.LENGTH_LONG).show()
                }.onFailure { error ->
                    Toast.makeText(context, "PDF import failed: ${error.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    var pendingOfficeUri by remember { mutableStateOf<Uri?>(null) }
    var pendingOfficeName by remember { mutableStateOf("") }
    val officePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !isProcessing) {
            pendingOfficeUri = uri
            pendingOfficeName = runCatching {
                context.contentResolver.query(
                    uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull() ?: uri.lastPathSegment.orEmpty()
        }
    }
    var libraryFilter by remember { mutableStateOf("All") }
    // Folder assignments are local library labels; original files stay in public storage.
    val libraryPrefs = remember { context.getSharedPreferences("docutils_library", android.content.Context.MODE_PRIVATE) }
    var folderNames by remember {
        mutableStateOf(libraryPrefs.getStringSet("folders", setOf("Bills", "ID Cards", "Personal"))!!.toSet())
    }
    var folderAssignments by remember { mutableStateOf(emptyMap<String, String>()) }
    var newFolderDialog by remember { mutableStateOf(false) }
    var folderDraft by remember { mutableStateOf("") }
    var moveTarget by remember { mutableStateOf<DocumentStorage.SavedItem?>(null) }
    var renameTarget by remember { mutableStateOf<DocumentStorage.SavedItem?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<DocumentStorage.SavedItem?>(null) }
    var selectedFolder by remember { mutableStateOf<String?>(null) }
    var librarySearch by remember { mutableStateOf("") }
    var sortNewestFirst by remember { mutableStateOf(true) }
    var fileMenuUri by remember { mutableStateOf<String?>(null) }
    fun folderOf(uri: Uri): String = folderAssignments[uri.toString()]
        ?: libraryPrefs.getString("folder_" + uri.toString(), "")!!
    fun assignFolder(uri: Uri, folder: String) {
        libraryPrefs.edit().putString("folder_" + uri.toString(), folder).apply()
        folderAssignments = folderAssignments + (uri.toString() to folder)
    }
    if (newFolderDialog) {
        AlertDialog(
            onDismissRequest = { newFolderDialog = false },
            title = { Text("Create Folder") },
            text = { OutlinedTextField(value = folderDraft, onValueChange = { folderDraft = it }, label = { Text("Folder name") }) },
            confirmButton = {
                TextButton(onClick = {
                    val name = folderDraft.trim()
                    if (name.isNotEmpty() && name.length <= 40 && name !in folderNames) {
                        folderNames = folderNames + name
                        libraryPrefs.edit().putStringSet("folders", folderNames).apply()
                    }
                    newFolderDialog = false
                    folderDraft = ""
                }) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { newFolderDialog = false }) { Text("Cancel") } }
        )
    }
    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename document") },
            text = { OutlinedTextField(value = renameDraft, onValueChange = { renameDraft = it.take(100) }, label = { Text("Filename (without extension)") }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = {
                    val ok = runCatching { DocumentStorage.rename(context, target, renameDraft) }.getOrDefault(false)
                    Toast.makeText(context, if (ok) "Document renamed" else "Unable to rename document", Toast.LENGTH_LONG).show()
                    if (ok) recentFiles = runCatching { DocumentStorage.recentFiles(context, 500) }.getOrDefault(recentFiles)
                    renameTarget = null
                }, enabled = renameDraft.isNotBlank()) { Text("Rename") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("Cancel") } }
        )
    }
    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete document?") },
            text = { Text("Permanently delete ${target.name}? This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    val ok = runCatching { DocumentStorage.delete(context, target) }.getOrDefault(false)
                    if (ok) {
                        libraryPrefs.edit().remove("folder_" + target.uri.toString()).apply()
                        folderAssignments = folderAssignments - target.uri.toString()
                        recentFiles = runCatching { DocumentStorage.recentFiles(context, 500) }.getOrDefault(recentFiles.filterNot { it.uri == target.uri })
                    }
                    Toast.makeText(context, if (ok) "Document deleted" else "Unable to delete document", Toast.LENGTH_LONG).show()
                    deleteTarget = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Cancel") } }
        )
    }
    moveTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { moveTarget = null },
            title = { Text("Organize in folder") },
            text = {
                Column {
                    (listOf("Unfiled") + folderNames.sorted()).forEach { name ->
                        TextButton(onClick = {
                            assignFolder(target.uri, if (name == "Unfiled") "" else name)
                            moveTarget = null
                        }) { Text(name) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { moveTarget = null }) { Text("Close") } }
        )
    }

    savedViewerItem?.let { item ->
        DocumentViewer(uri = item.uri, isPdf = item.isPdf, onClose = { savedViewerItem = null })
    }

    fun openSaved(item: DocumentStorage.SavedItem) {
        savedViewerItem = item
    }
    var feedback by remember { mutableStateOf<String?>(null) }
    var compressionQuality by remember { mutableFloatStateOf(75f) }
    var scanAppearance by remember { mutableStateOf(ScanAppearance.ORIGINAL) }
    var documentName by remember { mutableStateOf("Document") }
    fun pdfUri(file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.provider", file)


    val scanLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            val pages = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
                ?.pages?.map { it.imageUri }.orEmpty()
            val allowed = pages.size
            val saved = pages.take(allowed).mapNotNull { runCatching { DocumentStorage.saveScannedImage(context, it) }.getOrNull() }
            selectedUris = selectedUris + saved
            feedback = "${saved.size} cropped image(s) saved to ${DocumentStorage.imageDisplayPath(context)}"
            recentFiles = runCatching { DocumentStorage.recentFiles(context, 500) }.getOrDefault(recentFiles)
        }
    }

    var pendingCameraUri by remember { mutableStateOf<Uri?>(null) }
    val cameraCapture = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { captured ->
        if (captured) {
            pendingCameraUri?.let { uri ->
                runCatching { DocumentStorage.saveScannedImage(context, uri) }.onSuccess { saved ->
                    selectedUris = selectedUris + saved
                    feedback = "Photo saved to ${DocumentStorage.imageDisplayPath(context)}"
                    recentFiles = runCatching { DocumentStorage.recentFiles(context) }.getOrDefault(recentFiles)
                }.onFailure { Toast.makeText(context, "Unable to save photo", Toast.LENGTH_LONG).show() }
            }
        }
        pendingCameraUri = null
    }
    val cameraPermission = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            val photo = File(context.cacheDir, "Scan_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", photo)
            pendingCameraUri = uri
            cameraCapture.launch(uri)
        } else {
            Toast.makeText(context, "Camera permission is required to scan", Toast.LENGTH_LONG).show()
        }
    }

    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(100)
    ) { uris ->
        if (uris.isNotEmpty() && !autoCropInProgress) {
            // Preserve originals and apply a safe automatic crop before the
            // user reviews or converts any selected gallery photo.
            autoCropInProgress = true
            feedback = "Detecting document edges in ${uris.size} image(s)…"
            coroutineScope.launch {
                try {
                    val prepared = withContext(Dispatchers.IO) {
                        uris.mapNotNull { source ->
                            val original = runCatching { DocumentStorage.saveScannedImage(context, source) }.getOrNull()
                            if (original == null) null else {
                                val cropped = runCatching { AutoDocumentCropper.autoCrop(context, original) }.getOrNull()
                                Triple(cropped ?: original, original, cropped != null)
                            }
                        }
                    }
                    selectedUris = selectedUris + prepared.map { it.first }
                    autoCropOriginals = autoCropOriginals + prepared
                        .filter { it.third }.associate { it.first to it.second }
                    autoCroppedUris = autoCroppedUris + prepared
                        .filter { it.third }.map { it.first }
                    recentFiles = runCatching { DocumentStorage.recentFiles(context, 500) }.getOrDefault(recentFiles)
                    val croppedCount = prepared.count { it.third }
                    feedback = "${prepared.size} image(s) ready • ${croppedCount} auto-cropped. Review each page; adjust a crop or convert directly to PDF."
                    if (prepared.size < uris.size) feedback += " Some images could not be saved."
                } catch (error: Exception) {
                    feedback = "Automatic cropping interrupted: ${error.message}. Try selecting images again."
                } finally {
                    autoCropInProgress = false
                }
            }
        }
    }

    cropUri?.let { uri ->
        var left by remember(uri) { mutableFloatStateOf(0f) }
        var top by remember(uri) { mutableFloatStateOf(0f) }
        var right by remember(uri) { mutableFloatStateOf(1f) }
        var bottom by remember(uri) { mutableFloatStateOf(1f) }
        var cropSaving by remember(uri) { mutableStateOf(false) }
        val source = remember(uri) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, BitmapFactory.Options().apply { inSampleSize = 2 })
                }
            }.getOrNull()
        }
        AlertDialog(
            onDismissRequest = { if (!cropSaving) cropUri = null },
            title = { Text("Crop selected image") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    if (source != null) {
                        val x = (left * source.width).toInt().coerceIn(0, source.width - 1)
                        val y = (top * source.height).toInt().coerceIn(0, source.height - 1)
                        val w = ((right - left) * source.width).toInt().coerceIn(1, source.width - x)
                        val h = ((bottom - top) * source.height).toInt().coerceIn(1, source.height - y)
                        val croppedPreview = remember(source, x, y, w, h) {
                            android.graphics.Bitmap.createBitmap(source, x, y, w, h)
                        }
                        Image(
                            bitmap = croppedPreview.asImageBitmap(),
                            contentDescription = "Crop preview",
                            modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
                            contentScale = ContentScale.Fit
                        )
                        Text("Left edge")
                        Slider(value = left, onValueChange = { left = it }, valueRange = 0f..(right - 0.05f).coerceAtLeast(0f))
                        Text("Right edge")
                        Slider(value = right, onValueChange = { right = it }, valueRange = (left + 0.05f).coerceAtMost(1f)..1f)
                        Text("Top edge")
                        Slider(value = top, onValueChange = { top = it }, valueRange = 0f..(bottom - 0.05f).coerceAtLeast(0f))
                        Text("Bottom edge")
                        Slider(value = bottom, onValueChange = { bottom = it }, valueRange = (top + 0.05f).coerceAtMost(1f)..1f)
                        Text("The original image will be kept. Save creates a new cropped image.")
                    } else Text("Unable to read image")
                }
            },
            confirmButton = {
                TextButton(enabled = source != null && !cropSaving, onClick = {
                    cropSaving = true
                    coroutineScope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                val bitmap = source ?: error("Image unavailable")
                                val x = (left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
                                val y = (top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
                                val w = ((right - left) * bitmap.width).toInt().coerceIn(1, bitmap.width - x)
                                val h = ((bottom - top) * bitmap.height).toInt().coerceIn(1, bitmap.height - y)
                                val cropped = android.graphics.Bitmap.createBitmap(bitmap, x, y, w, h)
                                val temp = File(context.cacheDir, "Cropped_${System.nanoTime()}.jpg")
                                try {
                                    temp.outputStream().use { cropped.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it) }
                                    DocumentStorage.saveScannedImage(context, Uri.fromFile(temp))
                                } finally { temp.delete() }
                            }
                        }
                        cropSaving = false
                        result.onSuccess { saved ->
                            val index = selectedUris.indexOf(uri)
                            if (index >= 0) {
                                val updated = selectedUris.toMutableList()
                                updated[index] = saved
                                selectedUris = updated
                                autoCropOriginals = (autoCropOriginals - uri) +
                                    (saved to (autoCropOriginals[uri] ?: uri))
                                autoCroppedUris = (autoCroppedUris - uri) + saved
                            } else selectedUris = selectedUris + saved
                            recentFiles = runCatching { DocumentStorage.recentFiles(context, 500) }.getOrDefault(recentFiles)
                            feedback = "Adjusted crop saved to ${DocumentStorage.imageDisplayPath(context)}"
                            cropUri = null
                        }.onFailure { feedback = "Unable to crop image: ${it.message}" }
                    }
                }) { Text(if (cropSaving) "Saving…" else "Save crop") }
            },
            dismissButton = { TextButton(enabled = !cropSaving, onClick = { cropUri = null }) { Text("Cancel") } }
        )
    }

    previewUri?.let { uri ->
        AlertDialog(
            onDismissRequest = { previewUri = null },
            title = { Text("Document preview") },
            text = {
                val bitmap = remember(uri) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.use { stream ->
                            BitmapFactory.decodeStream(stream, null, BitmapFactory.Options().apply { inSampleSize = 2 })?.asImageBitmap()
                        }
                    }.getOrNull()
                }
                if (bitmap != null) Image(
                    bitmap = bitmap,
                    contentDescription = "Full document preview",
                    modifier = Modifier.fillMaxWidth().heightIn(max = 550.dp),
                    contentScale = ContentScale.Fit
                ) else Text("Preview unavailable")
            },
            confirmButton = { TextButton(onClick = { previewUri = null }) { Text("Close") } }
        )
    }

    if (showAdDiagnostics) {
        AlertDialog(
            onDismissRequest = { showAdDiagnostics = false },
            title = { Text("Advertising status") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Ad-free purchase: " + if (isProUser) "Active" else "Not active")
                    Text("Consent permits ad requests: " + if (adsAllowed) "Yes" else "No / not yet")
                    Text("Banner: " + bannerStatus)
                    Text("Interstitial: " + interstitialStatus)
                    bannerErrorCode?.let { code ->
                        Text("Banner error code: $code")
                        if (code == 3) Text("No fill: Google did not return an ad for this request.")
                    }
                    Text(
                        "A missing ad may be caused by consent, availability, AdMob account review, or network settings. This screen displays no personal data.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showAdDiagnostics = false
                    if (!isProUser && adsAllowed) {
                        bannerStatus = "Retrying"
                        bannerErrorCode = null
                        bannerRetry++
                    }
                }) { Text("Retry banner") }
            },
            dismissButton = { TextButton(onClick = { showAdDiagnostics = false }) { Text("Close") } }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("DocUtils Pro") },
                actions = {
                    Box {
                            TextButton(onClick = { moreMenuExpanded = true }) { Text("More") }
                            DropdownMenu(
                                expanded = moreMenuExpanded,
                                onDismissRequest = { moreMenuExpanded = false }
                            ) {
                                if (BuildConfig.PRIVACY_POLICY_URL.isNotBlank()) {
                                    DropdownMenuItem(
                                        text = { Text("Privacy policy") },
                                        onClick = {
                                            moreMenuExpanded = false
                                            runCatching {
                                                context.startActivity(
                                                    Intent(Intent.ACTION_VIEW, Uri.parse(BuildConfig.PRIVACY_POLICY_URL))
                                                )
                                            }.onFailure {
                                                Toast.makeText(context, "Unable to open privacy policy", Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("Ad status (testing)") },
                                    onClick = {
                                        moreMenuExpanded = false
                                        showAdDiagnostics = true
                                    }
                                )
                                if (privacyOptionsRequired) {
                                    DropdownMenuItem(
                                        text = { Text("Ad privacy choices") },
                                        onClick = {
                                            moreMenuExpanded = false
                                            onPrivacyOptions()
                                        }
                                    )
                                }
                                if (showPurchaseControls) DropdownMenuItem(
                                    text = { Text("Restore ad-free purchase") },
                                    onClick = {
                                        moreMenuExpanded = false
                                        onRestorePurchases()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Version ${BuildConfig.VERSION_NAME}") },
                                    enabled = false,
                                    onClick = {}
                                )
                            }
                        }
                    if (showPurchaseControls && !isProUser && purchaseAvailable) {
                        Button(onClick = onBuyPro) { Text("Go Ad-Free") }
                    }
                }
            )
        },
        bottomBar = {
            if (!isProUser && adsAllowed) {
                // Keep the document workspace full-height until an ad is loaded.
                // No empty banner strip on no-fill/offline/error responses.
                var bannerLoaded by remember(bannerRetry) { mutableStateOf(false) }
                var bannerFailed by remember(bannerRetry) { mutableStateOf(false) }
                val bannerContext = LocalContext.current
                val bannerView = remember(bannerContext, bannerRetry) {
                    AdView(bannerContext).apply {
                        setAdSize(AdSize.BANNER)
                        adUnitId = BuildConfig.ADMOB_BANNER_ID
                    }
                }
                DisposableEffect(bannerView) {
                    bannerStatus = "Loading"
                    bannerErrorCode = null
                    bannerView.adListener = object : AdListener() {
                        override fun onAdLoaded() {
                            bannerLoaded = true
                            bannerFailed = false
                            bannerStatus = "Loaded"
                            bannerErrorCode = null
                        }
                        override fun onAdFailedToLoad(error: LoadAdError) {
                            bannerLoaded = false
                            bannerFailed = true
                            bannerStatus = "Request failed"
                            bannerErrorCode = error.code
                            android.util.Log.w("DocUtilsAds", "Banner failed with code " + error.code)
                        }
                    }
                    bannerView.loadAd(AdRequest.Builder().build())
                    onDispose {
                        bannerView.destroy()
                    }
                }
                // Give the native AdView full height while loading. A 1dp
                // placeholder could prevent measuring/rendering and harm loading.
                // Only collapse after a definite load failure.
                Box(
                    modifier = Modifier.fillMaxWidth()
                        .height(if (bannerFailed) 0.dp else 58.dp),
                    contentAlignment = Alignment.Center
                ) {
                    AndroidView(
                        factory = { bannerView },
                        modifier = Modifier.fillMaxWidth().height(50.dp)
                    )
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            OutlinedButton(
                onClick = {
                    officePicker.launch(arrayOf(
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        "application/msword",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                        "application/vnd.ms-excel"
                    ))
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Select Word / Excel file") }
            OutlinedButton(
                onClick = { exportedPdfPicker.launch(arrayOf("application/pdf")) },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Import exported PDF") }
            Text(
                "Office files convert offline, but complex formatting may vary. For exact layout, export to PDF in your Office app and import it here.",
                style = MaterialTheme.typography.bodySmall
            )
            pendingOfficeUri?.let { source ->
                Text("Selected: $pendingOfficeName", style = MaterialTheme.typography.bodyMedium)
                Button(
                    enabled = !isProcessing,
                    onClick = {
                        val name = pendingOfficeName
                        coroutineScope.launch {
                            isProcessing = true
                            val result = withContext(Dispatchers.IO) {
                                val mime = context.contentResolver.getType(source).orEmpty()
                                val filename = if (name.endsWith(".docx", true) || name.endsWith(".xlsx", true)) {
                                    name
                                } else when (mime) {
                                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "Imported_document.docx"
                                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "Imported_document.xlsx"
                                    else -> name
                                }
                                OfficePdfConverter.convert(context, source, filename, true)
                            }
                            isProcessing = false
                            result.onSuccess { saved ->
                                pendingOfficeUri = null
                                pendingOfficeName = ""
                                recentFiles = runCatching { DocumentStorage.recentFiles(context, 500) }.getOrDefault(recentFiles)
                                val convertedItem = recentFiles.firstOrNull { it.uri == saved }
                                    ?: DocumentStorage.SavedItem(saved, "Converted document.pdf", true)
                                Toast.makeText(context, "PDF saved.", Toast.LENGTH_LONG).show()
                                // Office conversions previously bypassed the AdMob
                                // completion hook and opened the viewer immediately.
                                onShowAd {
                                    savedViewerItem = convertedItem
                                }
                            }.onFailure { error ->
                                Toast.makeText(context, "Conversion failed: ${error.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (isProcessing) "Converting…" else "Convert to PDF") }
                TextButton(onClick = { pendingOfficeUri = null; pendingOfficeName = "" }) {
                    Text("Remove selected file")
                }
            }

            Button(
                enabled = !autoCropInProgress && !isProcessing,
                onClick = {
                    photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (autoCropInProgress) "Auto-cropping images…" else "Select Images (${selectedUris.size} selected)")
            }

            OutlinedButton(
                onClick = {
                    if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        val photo = File(context.cacheDir, "Scan_${System.currentTimeMillis()}.jpg")
                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", photo)
                        pendingCameraUri = uri
                        cameraCapture.launch(uri)
                    } else {
                        cameraPermission.launch(Manifest.permission.CAMERA)
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Scan with Camera") }

            Button(onClick = {
                val options = GmsDocumentScannerOptions.Builder()
                    .setGalleryImportAllowed(true)
                    .setPageLimit(30)
                    .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                    .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                    .build()
                GmsDocumentScanning.getClient(options)
                    .getStartScanIntent(context as ComponentActivity)
                    .addOnSuccessListener { sender ->
                        scanLauncher.launch(IntentSenderRequest.Builder(sender).build())
                    }
                    .addOnFailureListener {
                        Toast.makeText(context, "Smart scan unavailable; use camera instead", Toast.LENGTH_LONG).show()
                    }
            }, modifier = Modifier.fillMaxWidth()) {
                Text("Smart Scan: Auto Crop & Enhance")
            }
            Text("Capture documents or select photos, then convert them into a PDF.")
            if (autoCropInProgress) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text("Auto-cropping selected photos. Keep the app open until the pages are ready.")
            }
            if (selectedUris.isNotEmpty()) {
                Text("Pages (in PDF order)", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Auto-cropped where a clear border was detected. Review the previews, adjust individual crops if needed, or convert to PDF.",
                    style = MaterialTheme.typography.bodySmall
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    itemsIndexed(selectedUris) { index, uri ->
                        Column(modifier = Modifier.width(132.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("Page ${index + 1}", style = MaterialTheme.typography.labelMedium)
                            Text(
                                if (uri in autoCroppedUris) "Auto-cropped" else "Original kept",
                                style = MaterialTheme.typography.labelSmall
                            )
                            TextButton(onClick = { cropUri = uri }) { Text("Adjust crop") }
                            autoCropOriginals[uri]?.let { original ->
                                TextButton(onClick = {
                                    val current = selectedUris.toMutableList()
                                    if (index in current.indices && current[index] == uri) {
                                        current[index] = original
                                        selectedUris = current
                                        autoCropOriginals = autoCropOriginals - uri
                                        autoCroppedUris = autoCroppedUris - uri
                                    }
                                }) { Text("Use original") }
                            }
                            val preview = remember(uri) {
                                runCatching {
                                    context.contentResolver.openInputStream(uri)?.use { stream ->
                                        val options = BitmapFactory.Options().apply { inSampleSize = 8 }
                                        BitmapFactory.decodeStream(stream, null, options)?.asImageBitmap()
                                    }
                                }.getOrNull()
                            }
                            if (preview != null) {
                                Image(
                                    bitmap = preview,
                                    contentDescription = "Page ${index + 1} preview",
                                    modifier = Modifier.fillMaxWidth().height(140.dp).clickable { previewUri = uri },
                                    contentScale = ContentScale.Fit
                                )
                            } else {
                                Text("Preview unavailable")
                            }
                            Text("Tap image to preview", style = MaterialTheme.typography.labelSmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                TextButton(onClick = {
                                    if (index > 0) {
                                        val pages = selectedUris.toMutableList()
                                        java.util.Collections.swap(pages, index, index - 1)
                                        selectedUris = pages
                                    }
                                }, enabled = index > 0) { Text("←") }
                                TextButton(onClick = {
                                    if (index < selectedUris.lastIndex) {
                                        val pages = selectedUris.toMutableList()
                                        java.util.Collections.swap(pages, index, index + 1)
                                        selectedUris = pages
                                    }
                                }, enabled = index < selectedUris.lastIndex) { Text("→") }
                            }
                            TextButton(onClick = {
                                selectedUris = selectedUris.filterIndexed { i, _ -> i != index }
                            }) { Text("Remove") }
                        }
                    }
                }
                OutlinedTextField(
                    value = documentName,
                    onValueChange = { documentName = it.take(60) },
                    label = { Text("PDF filename") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("PDF image appearance", style = MaterialTheme.typography.titleMedium)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(ScanAppearance.ORIGINAL to "Original", ScanAppearance.ENHANCED to "Enhance", ScanAppearance.BLACK_AND_WHITE to "B&W").forEach { (mode, label) ->
                        if (scanAppearance == mode) Button(onClick = { scanAppearance = mode }, modifier = Modifier.weight(1f)) { Text(label) }
                        else OutlinedButton(onClick = { scanAppearance = mode }, modifier = Modifier.weight(1f)) { Text(label) }
                    }
                }
                Text("Original preserves the scanned image. Enhanced applies gentle contrast; B&W removes color. Choose Original for faint handwriting.", style = MaterialTheme.typography.bodySmall)
                Text("Compression preset")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    listOf("Small" to 50f, "Normal" to 75f, "High" to 95f).forEach { (label, quality) ->
                        OutlinedButton(onClick = { compressionQuality = quality }, modifier = Modifier.weight(1f)) {
                            Text(label)
                        }
                    }
                }
                Text("JPEG image quality: ${compressionQuality.toInt()}%")
                Slider(
                    value = compressionQuality,
                    onValueChange = { compressionQuality = it },
                    valueRange = 40f..95f
                )
                Button(
                    enabled = !autoCropInProgress && !isProcessing,
                    onClick = {
                        isProcessing = true
                        val safeName = documentName.trim().removeSuffix(".pdf")
                            .replace(Regex("[^a-zA-Z0-9 _-]"), "_")
                            .trim().ifEmpty { "Document" }
                        val outputFile = File(context.cacheDir, "${safeName}_${System.currentTimeMillis()}.pdf")

                        coroutineScope.launch {
                            val result = PdfProcessor.convertImagesToPdf(
                                context = context,
                                imageUris = selectedUris,
                                outputFile = outputFile,
                                compressionQuality = compressionQuality.toInt(),
                                appearance = scanAppearance,
                                watermarkText = null
                            )

                            isProcessing = false

                            result.onSuccess { file ->
                                val saved = withContext(Dispatchers.IO) { runCatching { DocumentStorage.savePdf(context, file) } }
                                if (saved.isFailure) {
                                    feedback = "PDF created but automatic save failed"
                                    return@onSuccess
                                }
                                latestSavedPdfUri = saved.getOrNull()
                                latestPdf = file
                                recentFiles = runCatching { DocumentStorage.recentFiles(context) }.getOrDefault(recentFiles)
                                feedback = "Saved to ${DocumentStorage.pdfDisplayPath(context)} • ${selectedUris.size} page(s) • ${file.length() / 1024} KB"
                                // Show interstitial ad before triggering share/view intent
                                onShowAd {
                                    val uri = latestSavedPdfUri ?: pdfUri(file)
                                    val intent = Intent(Intent.ACTION_VIEW).apply {
                                        setDataAndType(uri, "application/pdf")
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    runCatching { context.startActivity(Intent.createChooser(intent, "Open PDF")) }
                                        .onFailure { Toast.makeText(context, "No PDF viewer found. The PDF is saved in ${DocumentStorage.pdfDisplayPath(context)}.", Toast.LENGTH_LONG).show() }
                                }
                            }.onFailure {
                                Toast.makeText(context, "Failed to create PDF", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (isProcessing) "Converting..." else "Convert to Compressed PDF")
                }
            }
            if (selectedUris.isNotEmpty()) {
                OutlinedButton(onClick = {
                    val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = "image/*"
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(selectedUris))
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(intent, "Share Images"))
                }, modifier = Modifier.fillMaxWidth()) { Text("Share Images") }
            }
            HorizontalDivider()
            Text("My Files & Folders", style = MaterialTheme.typography.titleLarge)
            Text("Automatically saved to ${DocumentStorage.pdfDisplayPath(context)} and ${DocumentStorage.imageDisplayPath(context)}", style = MaterialTheme.typography.bodySmall)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("All", "PDFs", "Images").forEach { category ->
                    val count = when (category) {
                        "PDFs" -> recentFiles.count { it.isPdf }
                        "Images" -> recentFiles.count { !it.isPdf }
                        else -> recentFiles.size
                    }
                    if (libraryFilter == category) Button(
                        onClick = { libraryFilter = category },
                        modifier = Modifier.weight(1f)
                    ) { Text("$category ($count)", maxLines = 1) }
                    else OutlinedButton(
                        onClick = { libraryFilter = category },
                        modifier = Modifier.weight(1f)
                    ) { Text("$category ($count)", maxLines = 1) }
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { newFolderDialog = true }, modifier = Modifier.weight(1f)) { Text("+ Folder") }
                OutlinedButton(onClick = { sortNewestFirst = !sortNewestFirst }, modifier = Modifier.weight(1f)) {
                    Text(if (sortNewestFirst) "Newest" else "Oldest")
                }
                OutlinedButton(onClick = {
                    recentFiles = runCatching { DocumentStorage.recentFiles(context, 500) }.getOrDefault(recentFiles)
                }, modifier = Modifier.weight(1f)) { Text("Refresh") }
            }
            OutlinedTextField(
                value = librarySearch,
                onValueChange = { librarySearch = it },
                label = { Text("Search saved files") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Text("Folders (${folderNames.size})", style = MaterialTheme.typography.titleMedium, modifier = Modifier.align(Alignment.Start))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (selectedFolder == null) Button(onClick = { selectedFolder = null }) { Text("All (${recentFiles.size})") }
                else OutlinedButton(onClick = { selectedFolder = null }) { Text("All (${recentFiles.size})") }
                folderNames.sorted().take(3).forEach { name ->
                    TextButton(onClick = { selectedFolder = if (selectedFolder == name) null else name }) {
                        Text("${if (selectedFolder == name) "✓ " else ""}$name (${recentFiles.count { folderOf(it.uri) == name }})", maxLines = 1)
                    }
                }
            }
            folderNames.sorted().drop(3).forEach { name ->
                TextButton(onClick = { selectedFolder = if (selectedFolder == name) null else name }) {
                    Text("${if (selectedFolder == name) "✓ " else ""}$name (${recentFiles.count { folderOf(it.uri) == name }})")
                }
            }
            val visibleFiles = recentFiles.filter { item ->
                (libraryFilter == "All" || (libraryFilter == "PDFs" && item.isPdf) ||
                    (libraryFilter == "Images" && !item.isPdf)) &&
                    (selectedFolder == null || folderOf(item.uri) == selectedFolder) &&
                    item.name.contains(librarySearch.trim(), ignoreCase = true)
            }.let { if (sortNewestFirst) it else it.reversed() }
            if (visibleFiles.isEmpty()) {
                Text("No matching documents. Scan or convert a document to add one.")
            } else {
                visibleFiles.forEach { item ->
                    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val thumb = remember(item.uri) {
                                runCatching {
                                    if (item.isPdf) {
                                        context.contentResolver.openFileDescriptor(item.uri, "r")?.use { descriptor ->
                                            PdfRenderer(descriptor).use { renderer ->
                                                if (renderer.pageCount > 0) {
                                                    renderer.openPage(0).use { page ->
                                                        val width = 110
                                                        val height = (page.height.toFloat() * width / page.width).toInt().coerceIn(80, 160)
                                                        val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
                                                        bitmap.eraseColor(android.graphics.Color.WHITE)
                                                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                                        bitmap.asImageBitmap()
                                                    }
                                                } else null
                                            }
                                        }
                                    } else {
                                        context.contentResolver.openInputStream(item.uri)?.use {
                                            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 12 })?.asImageBitmap()
                                        }
                                    }
                                }.getOrNull()
                            }
                            if (thumb != null) Image(
                                bitmap = thumb,
                                contentDescription = "Preview of ${item.name}",
                                modifier = Modifier.size(width = 58.dp, height = 76.dp).clickable { openSaved(item) },
                                contentScale = ContentScale.Fit
                            ) else Text(if (item.isPdf) "PDF" else "IMG", style = MaterialTheme.typography.labelLarge)
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                Text(if (item.isPdf) "PDF document" else "Scanned image", style = MaterialTheme.typography.bodySmall)
                                Text(if (item.isPdf) "PDF" else "IMAGE", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
                                val folder = folderOf(item.uri)
                                if (folder.isNotEmpty()) Text("Folder: $folder", style = MaterialTheme.typography.labelSmall)
                            }
                            Box {
                                TextButton(onClick = { fileMenuUri = item.uri.toString() }) { Text("⋮") }
                                DropdownMenu(
                                    expanded = fileMenuUri == item.uri.toString(),
                                    onDismissRequest = { fileMenuUri = null }
                                ) {
                                    DropdownMenuItem(text = { Text("Open") }, onClick = {
                                        fileMenuUri = null
                                        openSaved(item)
                                    })
                                    DropdownMenuItem(text = { Text("Rename") }, onClick = {
                                        fileMenuUri = null
                                        renameTarget = item
                                        renameDraft = item.name.substringBeforeLast(".")
                                    })
                                    DropdownMenuItem(text = { Text("Delete") }, onClick = {
                                        fileMenuUri = null
                                        deleteTarget = item
                                    })
                                    DropdownMenuItem(text = { Text("Move to folder") }, onClick = {
                                        fileMenuUri = null
                                        moveTarget = item
                                    })
                                    DropdownMenuItem(text = { Text("Share") }, onClick = {
                                        fileMenuUri = null
                                        val share = Intent(Intent.ACTION_SEND).apply {
                                            type = if (item.isPdf) "application/pdf" else "image/jpeg"
                                            putExtra(Intent.EXTRA_STREAM, item.uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(Intent.createChooser(share, "Share file"))
                                    })
                                }
                            }
                        }
                    }
                }
            }
            feedback?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            latestPdf?.let { file ->
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "application/pdf"
                            putExtra(Intent.EXTRA_STREAM, latestSavedPdfUri ?: pdfUri(file))
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(intent, "Share PDF"))
                    }
                ) { Text("Share PDF") }
            }
        }
    }
}
