package org.lineageos.pcdisks

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Bundle
import android.view.WindowInsetsController
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.ViewModelProvider
import org.lineageos.pcdisks.ui.DisksScreen
import org.lineageos.pcdisks.ui.DisksTheme

/** The Disks window. Plugged and unplugged disks refresh it, and so does a light poll while it is in front. */
class MainActivity : ComponentActivity() {
    private lateinit var viewModel: DisksViewModel
    private var onPicked: (Uri) -> Unit = {}

    /** Images are picked with the system file picker; the file's descriptor then goes to pc-disksd. */
    private val newFile = registerForActivityResult(ActivityResultContracts.CreateDocument(IMAGE_TYPE)) { uri -> uri?.let(onPicked) }
    private val oldFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(onPicked) }

    fun pickNewFile(name: String, then: (Uri) -> Unit) {
        onPicked = then
        newFile.launch(name)
    }

    fun pickFile(then: (Uri) -> Unit) {
        onPicked = then
        oldFile.launch(arrayOf("*/*"))
    }

    private val hotplug = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            viewModel.refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel = ViewModelProvider(this)[DisksViewModel::class.java]
        setContent {
            DisksTheme {
                DisksScreen(viewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        registerReceiver(hotplug, filter, RECEIVER_NOT_EXPORTED)
        viewModel.refresh()
        viewModel.startWatching()
    }

    companion object {
        private const val IMAGE_TYPE = "application/octet-stream"
    }

    override fun onPause() {
        unregisterReceiver(hotplug)
        viewModel.stopWatching()
        super.onPause()
    }

    // These activities declare uiMode in configChanges, so a theme switch does not recreate them and the
    // caption the shell draws (it reads the window's light/dark system bars appearance, set once from
    // the theme at creation) would keep the old color. Update it by hand on a live switch.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val isNight = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val light = WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (isNight) 0 else light, light)
    }
}
