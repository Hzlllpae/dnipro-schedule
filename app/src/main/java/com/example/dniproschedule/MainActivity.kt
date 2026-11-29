package com.example.dniproschedule

import android.content.Context
import android.os.Bundle
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

object DniproWebGroups {
    val codes = listOf(
        "1.1", "2.1", "3.1", "4.1", "5.1", "6.1",
        "7.1", "8.1", "9.1", "10.1", "11.1", "12.1",
        "13.1", "14.1", "15.1", "16.1", "17.1", "18.1"
    )

    fun displayNames(): List<String> = codes.map { "Група $it" }

    fun urlForGroup(groupLabel: String): String {
        val clean = groupLabel.removePrefix("Група").trim()
        val baseNumber = clean.substringBefore(".").trim()
        return "https://dnipro.energy-ua.info/grupa/$baseNumber"
    }
}

class WebPrefsManager(context: Context) {
    private val prefs = context.getSharedPreferences("dnipro_webview_prefs", Context.MODE_PRIVATE)

    fun loadGroup(): String? = prefs.getString("selected_group", null)

    fun saveGroup(group: String) {
        prefs.edit().putString("selected_group", group).apply()
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    DniproWebApp(prefs = WebPrefsManager(applicationContext))
                }
            }
        }
    }
}

@Composable
fun DniproWebApp(prefs: WebPrefsManager) {
    var selectedGroup by remember { mutableStateOf(prefs.loadGroup()) }
    var isPickingGroup by remember { mutableStateOf(selectedGroup == null) }
    var reloadKey by remember { mutableStateOf(0) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    if (isPickingGroup || selectedGroup == null) {
        WebGroupPickerScreen(
            groups = DniproWebGroups.displayNames(),
            currentGroup = selectedGroup,
            onSelectGroup = { chosen ->
                prefs.saveGroup(chosen)
                selectedGroup = chosen
                isPickingGroup = false
                reloadKey += 1
            }
        )
        return
    }

    val activeGroup = selectedGroup!!
    val targetUrl = remember(activeGroup) { DniproWebGroups.urlForGroup(activeGroup) }

    BackHandler(enabled = webViewRef?.canGoBack() == true) {
        webViewRef?.goBack()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = activeGroup,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { webViewRef?.reload() }) {
                    Text("Оновити")
                }
                OutlinedButton(onClick = { isPickingGroup = true }) {
                    Text("Група")
                }
            }
        }

        key("$targetUrl#$reloadKey") {
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .weight(1f),
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        webViewClient = WebViewClient()
                        webChromeClient = WebChromeClient()
                        loadUrl(targetUrl)
                        webViewRef = this
                    }
                },
                update = { webView ->
                    webViewRef = webView
                }
            )
        }
    }
}

@Composable
private fun WebGroupPickerScreen(
    groups: List<String>,
    currentGroup: String?,
    onSelectGroup: (String) -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text(
                text = "Оберіть вашу групу",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Відкриється сторінка вашої групи на dnipro.energy-ua.info.",
                style = MaterialTheme.typography.bodyMedium
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        items(groups) { group ->
            val selected = group == currentGroup
            Button(
                onClick = { onSelectGroup(group) },
                modifier = Modifier.fillMaxWidth(),
                colors = if (selected) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors()
            ) {
                Text(text = group, modifier = Modifier.padding(vertical = 4.dp))
            }
        }
    }
}
