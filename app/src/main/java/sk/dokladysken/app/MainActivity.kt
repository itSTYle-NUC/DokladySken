package sk.dokladysken.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sk.dokladysken.app.model.DocMetadata
import sk.dokladysken.app.model.DocType
import sk.dokladysken.app.model.PaymentMethod
import sk.dokladysken.app.model.TargetBucket
import sk.dokladysken.app.storage.AppConfig
import sk.dokladysken.app.storage.PendingQueue
import sk.dokladysken.app.storage.QueuedDoc
import sk.dokladysken.app.storage.UploadSettings
import sk.dokladysken.app.upload.DriveUploadWorker
import sk.dokladysken.app.upload.DriveWebhookClient
import sk.dokladysken.app.upload.UploadOutcome
import java.io.File
import kotlin.system.exitProcess

private data class JustScannedDoc(
    val file: File,
    val pageCount: Int,
    val summary: String
)

class MainActivity : ComponentActivity() {

    private var incomingSharedPdf by mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)

        setContent {
            MaterialTheme {
                DokladySkenScreen(
                    activity = this,
                    sharedPdfUri = incomingSharedPdf,
                    onSharedPdfHandled = { incomingSharedPdf = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "application/pdf") {
            incomingSharedPdf = IntentCompat.getParcelableExtra(
                intent,
                Intent.EXTRA_STREAM,
                Uri::class.java
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DokladySkenScreen(
    activity: Activity,
    sharedPdfUri: Uri?,
    onSharedPdfHandled: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var bucket by remember { mutableStateOf(TargetBucket.FIRMA_A) }
    var docType by remember { mutableStateOf(DocType.BLOCEK) }
    var payment by remember { mutableStateOf(PaymentMethod.KARTA) }
    var pendingDocs by remember { mutableStateOf(PendingQueue.listPending(context)) }
    var settings by remember { mutableStateOf(AppConfig.load(context)) }

    var showSettingsDialog by remember { mutableStateOf(false) }
    var justScannedDoc by remember { mutableStateOf<JustScannedDoc?>(null) }

    // Sledovanie stavu odosielania na pozadi cez WorkManager
    val workInfos by remember(context) {
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWorkFlow(DriveUploadWorker.UNIQUE_WORK_NAME)
    }.collectAsState(initial = emptyList())

    val activeWork = workInfos.firstOrNull {
        it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED
    } ?: workInfos.lastOrNull()

    val isUploading = activeWork?.state == WorkInfo.State.RUNNING
    val isWaitingNetwork = activeWork?.state == WorkInfo.State.ENQUEUED
    val lastError = if (activeWork?.state == WorkInfo.State.FAILED) {
        activeWork.outputData.getString(DriveUploadWorker.KEY_ERROR)
    } else null

    // Automaticke obnovenie zoznamu po kazdej zmene stavu WorkManagera
    LaunchedEffect(workInfos) {
        pendingDocs = PendingQueue.listPending(context)
    }

    // Ak pride PDF cez Share (e-mail), automaticky predvolime Faktura + Prevod
    LaunchedEffect(sharedPdfUri) {
        if (sharedPdfUri != null) {
            docType = DocType.FAKTURA
            payment = PaymentMethod.PREVOD
        }
    }

    val scannerOptions = remember {
        GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(false)
            .setPageLimit(10)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_PDF)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()
    }
    val scanner = remember { GmsDocumentScanning.getClient(scannerOptions) }

    val scannerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
            val pdf = scanResult?.pdf
            if (pdf != null) {
                runCatching {
                    val meta = DocMetadata(bucket = bucket, docType = docType, payment = payment)
                    PendingQueue.enqueuePdf(context, pdf.uri, meta, pdf.pageCount)
                }.onSuccess { savedFile ->
                    pendingDocs = PendingQueue.listPending(context)
                    justScannedDoc = JustScannedDoc(
                        file = savedFile,
                        pageCount = pdf.pageCount,
                        summary = "${bucket.label} • ${docType.label} • ${payment.label}"
                    )
                }.onFailure { e ->
                    Toast.makeText(context, "Chyba uloženia: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun launchScanner() {
        scanner.getStartScanIntent(activity)
            .addOnSuccessListener { intentSender ->
                scannerLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            }
            .addOnFailureListener { e ->
                Toast.makeText(context, "Chyba skenera: ${e.message}", Toast.LENGTH_LONG).show()
            }
    }

    fun shutdownAppCompletely() {
        // 1. Zastavi vsetky ulohy na pozadi (WorkManager)
        DriveUploadWorker.cancelAll(context)
        // 2. Vycisti docasnu cache skenera (neodoslane PDF v pending_uploads ostanu zachovane)
        runCatching {
            context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        }
        // 3. Odstrani ulohu zo zoznamu poslednych aplikacii a ukonci proces Androidu
        activity.finishAndRemoveTask()
        Handler(Looper.getMainLooper()).postDelayed({
            Process.killProcess(Process.myPid())
            exitProcess(0)
        }, 150L)
    }

    // Dialog po kazdom naskenovanom doklade: Pridat dalsi / Ulozit a odoslat / Zahodit
    justScannedDoc?.let { scanned ->
        AlertDialog(
            onDismissRequest = { justScannedDoc = null },
            title = { Text("Doklad pripravený (${scanned.pageCount} str.)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(scanned.summary, fontWeight = FontWeight.Medium)
                    Text(
                        "Pripravené na odoslanie v tejto dávke: ${pendingDocs.size} ks",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Button(
                        onClick = {
                            justScannedDoc = null
                            launchScanner()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Pridať ďalší doklad")
                    }
                    FilledTonalButton(
                        onClick = {
                            justScannedDoc = null
                            if (settings.isConfigured) {
                                DriveUploadWorker.enqueue(context)
                                Toast.makeText(
                                    context,
                                    "Odosielam na Google Disk (${pendingDocs.size} ks)...",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                showSettingsDialog = true
                                Toast.makeText(
                                    context,
                                    "Doklad je uložený. Pre odoslanie nastav Disk.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Uložiť a odoslať na Disk")
                    }
                    TextButton(
                        onClick = {
                            PendingQueue.delete(scanned.file)
                            pendingDocs = PendingQueue.listPending(context)
                            justScannedDoc = null
                            Toast.makeText(context, "Sken zahodený", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Zahodiť tento sken", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {}
        )
    }

    // Dialog Nastavenia (URL Apps Scriptu + Tajny token + Test spojenia)
    if (showSettingsDialog) {
        SettingsDialog(
            initial = settings,
            onDismiss = { showSettingsDialog = false },
            onSave = { url, token ->
                AppConfig.save(context, url, token)
                settings = AppConfig.load(context)
                showSettingsDialog = false
                Toast.makeText(context, "Nastavenia uložené", Toast.LENGTH_SHORT).show()
                if (settings.isConfigured && pendingDocs.isNotEmpty()) {
                    DriveUploadWorker.enqueue(context)
                }
            },
            onTest = { url, token, onResult ->
                scope.launch {
                    val outcome = withContext(Dispatchers.IO) {
                        DriveWebhookClient.ping(UploadSettings(url.trim(), token.trim()))
                    }
                    onResult(outcome)
                }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Doklady Sken", fontWeight = FontWeight.Bold) },
                actions = {
                    IconButton(onClick = { showSettingsDialog = true }) {
                        Icon(Icons.Default.Settings, contentDescription = "Nastavenia Google Disku")
                    }
                    TextButton(
                        onClick = { shutdownAppCompletely() },
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_power_off),
                            contentDescription = "Vypnúť aplikáciu",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Vypnúť", fontWeight = FontWeight.SemiBold)
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (!settings.isConfigured) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            "Google Disk zatiaľ nie je prepojený.",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { showSettingsDialog = true }) {
                            Text("Nastaviť")
                        }
                    }
                }
            }

            if (sharedPdfUri != null) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "Prijaté PDF z e-mailu / zdieľania",
                            fontWeight = FontWeight.Bold
                        )
                        Text("Vyber firmu a úhradu nižšie, potom odošli na Disk.")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                runCatching {
                                    val meta = DocMetadata(bucket, docType, payment)
                                    PendingQueue.enqueuePdf(context, sharedPdfUri, meta)
                                }.onSuccess {
                                    pendingDocs = PendingQueue.listPending(context)
                                    onSharedPdfHandled()
                                    if (settings.isConfigured) {
                                        DriveUploadWorker.enqueue(context)
                                        Toast.makeText(context, "PDF odosielam na Disk...", Toast.LENGTH_SHORT).show()
                                    } else {
                                        Toast.makeText(context, "PDF uložené do fronty", Toast.LENGTH_SHORT).show()
                                    }
                                }.onFailure { e ->
                                    Toast.makeText(context, "Chyba uloženia: ${e.message}", Toast.LENGTH_LONG).show()
                                }
                            }) {
                                Text("Uložiť a odoslať")
                            }
                            OutlinedButton(onClick = onSharedPdfHandled) {
                                Text("Zrušiť")
                            }
                        }
                    }
                }
            }

            // 1. Cielova firma / sekcia
            Text("1. Firma / sekcia", style = MaterialTheme.typography.titleSmall)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TargetBucket.entries.forEach { item ->
                    FilterChip(
                        selected = bucket == item,
                        onClick = {
                            bucket = item
                            if (item == TargetBucket.FIRMA_B_PHM) {
                                docType = DocType.BLOCEK
                                payment = PaymentMethod.KARTA
                            }
                        },
                        label = { Text(item.label) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // 2. Typ dokladu
            Text("2. Typ dokladu", style = MaterialTheme.typography.titleSmall)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DocType.entries.forEach { item ->
                    FilterChip(
                        selected = docType == item,
                        onClick = {
                            docType = item
                            if (item == DocType.FAKTURA) {
                                payment = PaymentMethod.PREVOD
                            } else if (payment == PaymentMethod.PREVOD) {
                                payment = PaymentMethod.KARTA
                            }
                        },
                        label = { Text(item.label) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // 3. Sposob uhrady
            Text("3. Spôsob úhrady", style = MaterialTheme.typography.titleSmall)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PaymentMethod.entries.forEach { item ->
                    FilterChip(
                        selected = payment == item,
                        onClick = { payment = item },
                        label = { Text(item.label) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Hlavne skenovacie tlacidlo
            Button(
                onClick = { launchScanner() },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(58.dp)
            ) {
                Text(
                    "SKENOVAŤ (${bucket.label} • ${docType.label})",
                    style = MaterialTheme.typography.titleMedium
                )
            }

            HorizontalDivider()

            // Hlavicka fronty + tlacidlo rucneho odoslania
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    "Fronta na Google Disk (${pendingDocs.size})",
                    style = MaterialTheme.typography.titleSmall
                )
                if (pendingDocs.isNotEmpty() && !isUploading) {
                    FilledTonalButton(
                        onClick = {
                            if (settings.isConfigured) {
                                DriveUploadWorker.enqueue(context)
                            } else {
                                showSettingsDialog = true
                            }
                        }
                    ) {
                        Text("Odoslať teraz")
                    }
                }
            }

            if (isUploading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    "Odosielam na Google Disk...",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            } else if (isWaitingNetwork && pendingDocs.isNotEmpty()) {
                Text(
                    "Čaká na pripojenie – odošle sa automaticky po obnovení siete.",
                    style = MaterialTheme.typography.labelSmall
                )
            } else if (!lastError.isNullOrBlank() && pendingDocs.isNotEmpty()) {
                Text(
                    "Chyba odoslania: $lastError",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(pendingDocs, key = { it.file.name }) { item ->
                    PendingDocRow(
                        doc = item,
                        onDelete = {
                            PendingQueue.delete(item.file)
                            pendingDocs = PendingQueue.listPending(context)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsDialog(
    initial: UploadSettings,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit,
    onTest: (String, String, (UploadOutcome) -> Unit) -> Unit
) {
    var url by remember { mutableStateOf(initial.webhookUrl) }
    var token by remember { mutableStateOf(initial.secretToken) }
    var testing by remember { mutableStateOf(false) }
    var testMessage by remember { mutableStateOf<String?>(null) }
    var testOk by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Prepojenie na Google Disk") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Údaje sa uložia iba do tvojho telefónu (nikdy na GitHub).",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("Apps Script Web App URL") },
                    placeholder = { Text("https://script.google.com/macros/s/.../exec") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("Tajný token (min. 16 znakov)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedButton(
                    enabled = !testing && url.trim().startsWith("https://") && token.trim().length >= 16,
                    onClick = {
                        testing = true
                        testMessage = null
                        onTest(url, token) { outcome ->
                            testing = false
                            when (outcome) {
                                is UploadOutcome.Success -> {
                                    testOk = true
                                    testMessage = "OK: ${outcome.message}"
                                }
                                is UploadOutcome.AuthError -> {
                                    testOk = false
                                    testMessage = "Chyba: ${outcome.message}"
                                }
                                is UploadOutcome.RetryableError -> {
                                    testOk = false
                                    testMessage = "Chyba spojenia: ${outcome.message}"
                                }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (testing) "Testujem..." else "Otestovať spojenie")
                }

                testMessage?.let { msg ->
                    Text(
                        msg,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (testOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = url.trim().startsWith("https://") && token.trim().length >= 16,
                onClick = { onSave(url, token) }
            ) {
                Text("Uložiť")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Zrušiť")
            }
        }
    )
}

@Composable
private fun PendingDocRow(doc: QueuedDoc, onDelete: () -> Unit) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(doc.file.name, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                Text("${doc.sizeKb} KB • uložené mimo Galérie", style = MaterialTheme.typography.labelSmall)
            }
            TextButton(onClick = onDelete) {
                Text("Zmazať")
            }
        }
    }
}
