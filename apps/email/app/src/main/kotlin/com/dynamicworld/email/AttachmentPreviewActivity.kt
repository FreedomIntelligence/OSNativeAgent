package com.dynamicworld.email

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldAppKind
import com.dynamicworld.designsystem.WorldTheme
import com.dynamicworld.email.domain.EmailRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Real attachment bytes are rendered locally, with bounded image/PDF dimensions. */
class AttachmentPreviewActivity : ComponentActivity() {
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra("attachmentId").orEmpty()
        val title = intent.getStringExtra("filename").orEmpty()
        setContent { WorldTheme(WorldAppKind.PRODUCTIVITY) {
            var bitmap by remember { mutableStateOf<Bitmap?>(null) }
            var page by remember { mutableStateOf(0) }
            var pageCount by remember { mutableStateOf(1) }
            var errorText by remember { mutableStateOf("") }
            LaunchedEffect(id, page) {
                try {
                    val rendered = withContext(Dispatchers.IO) {
                        val repository = EmailRepository.get(this@AttachmentPreviewActivity)
                        val metadata = repository.publicAttachmentMetadata(id) ?: error("Attachment is no longer available")
                        val file = repository.publicAttachmentFile(id) ?: error("Attachment is no longer available")
                        if (metadata.getString("mimeType") == "application/pdf") {
                            PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
                                val count = renderer.pageCount
                                renderer.openPage(page.coerceIn(0, count - 1)).use { pdfPage ->
                                    val scale = minOf(1_600f / pdfPage.width, 2_000f / pdfPage.height, 2f)
                                    val image = Bitmap.createBitmap((pdfPage.width * scale).toInt().coerceAtLeast(1), (pdfPage.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                                    image.eraseColor(android.graphics.Color.WHITE)
                                    pdfPage.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    image to count
                                }
                            }
                        } else {
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeFile(file.absolutePath, bounds)
                            var sample = 1
                            while (bounds.outWidth / sample > 1_600 || bounds.outHeight / sample > 2_000) sample *= 2
                            val image = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                                ?: error("This attachment cannot be previewed")
                            image to 1
                        }
                    }
                    val previous = bitmap
                    bitmap = rendered.first; pageCount = rendered.second; errorText = ""
                    previous?.recycle()
                } catch (failure: Exception) { errorText = failure.message ?: "Cannot preview this attachment" }
            }
            Scaffold(topBar = { TopAppBar(title = { Text(title) }, navigationIcon = { TextButton(onClick = { finish() }) { Text("Back") } }) }) { padding ->
                Column(Modifier.fillMaxSize().padding(padding).padding(16.dp)) {
                    if (errorText.isNotBlank()) Text(errorText)
                    bitmap?.let { Image(it.asImageBitmap(), title, modifier = Modifier.fillMaxWidth().weight(1f), contentScale = ContentScale.Fit) }
                    if (pageCount > 1) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { page-- }, enabled = page > 0) { Text("Previous") }
                        Text("${page + 1} / $pageCount")
                        TextButton(onClick = { page++ }, enabled = page < pageCount - 1) { Text("Next") }
                    }
                }
            }
        } }
    }
    companion object {
        fun intent(context: Context, attachment: JSONObject) = Intent(context, AttachmentPreviewActivity::class.java)
            .putExtra("attachmentId", attachment.getString("attachmentId"))
            .putExtra("filename", attachment.getString("filename"))
    }
}
