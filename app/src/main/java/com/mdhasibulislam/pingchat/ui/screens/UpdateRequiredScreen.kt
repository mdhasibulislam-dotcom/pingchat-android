package com.mdhasibulislam.pingchat.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.mdhasibulislam.pingchat.BuildConfig
import com.mdhasibulislam.pingchat.data.AppVersionGate
import kotlinx.coroutines.CancellationException

/**
 * R1 version gate (v3.2.8): blocking "update required" screen. This IS
 * the whole app while the build is too old — there is no back path and
 * no way around it. The Update button opens the download link from the
 * server config row; when no link is set yet, the screen says to get
 * the new version from Hasibul instead (no guessed store URL is ever
 * hardcoded — see AppVersionGate).
 */
@Composable
fun UpdateRequiredScreen(gateResult: AppVersionGate.GateResult) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "Update PingChat",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = "This version of PingChat is too old to keep working. " +
                "Please update to the latest version to continue chatting and calling.",
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Your version: ${BuildConfig.VERSION_NAME} " +
                "(${BuildConfig.VERSION_CODE})",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(24.dp))
        val updateUrl = gateResult.updateUrl
        if (!updateUrl.isNullOrBlank()) {
            Button(
                onClick = {
                    try {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(updateUrl))
                        context.startActivity(intent)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Bad URL in the config row — nothing else to do
                        // here; the text below still tells the user how
                        // to get the update.
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Update now")
            }
        } else {
            Text(
                text = "Ask Hasibul for the new version download link.",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center
            )
        }
    }
}
