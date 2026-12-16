package io.github.szymonbonkowski.myndhamr

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import com.google.ar.core.ArCoreApk
import io.github.szymonbonkowski.myndhamr.capture.CaptureRecorder
import io.github.szymonbonkowski.myndhamr.scan.v1.CaptureState

class MainActivity : ComponentActivity() {
    lateinit var recorder:CaptureRecorder; private set
    private lateinit var preview:GLSurfaceView
    private var requestedGuided=true
    private val statusText=mutableStateOf("Ready")
    private val captureActive=mutableStateOf(false)
    private val reviewing=mutableStateOf(false)
    private var pendingStart=false
    private var foreground=false
    private var commandReceiver:android.content.BroadcastReceiver?=null
    private val exportDocument=registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if(uri!=null) recorder.export(uri)
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val layout=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        preview=GLSurfaceView(this)
        recorder=CaptureRecorder(this,preview) { message -> runOnUiThread { statusText.value=message
            if (recorder.state !in listOf("STARTING","RECORDING")) {
                captureActive.value=false
                reviewing.value=false
            } } }
        layout.setOnApplyWindowInsetsListener { v,insets ->
            @Suppress("DEPRECATION")
            v.setPadding(insets.systemWindowInsetLeft,insets.systemWindowInsetTop,insets.systemWindowInsetRight,insets.systemWindowInsetBottom)
            insets
        }
        layout.addView(ComposeView(this).apply {
            setContent {
                CaptureGuidance(recorder.guide,statusText.value,captureActive.value,reviewing.value,
                    onStart={ guided -> startCapture(guided) },
                    onKeyframe={ recorder.markKeyframe() },
                    onReview={ recorder.review();reviewing.value=true },
                    onContinue={ recorder.resumeSelection();reviewing.value=false },
                    onFinish={ if(recorder.guide.value.preflight=="BLOCK") recorder.stop(CaptureState.INTERRUPTED) else recorder.stop();captureActive.value=false;reviewing.value=false },
                    onCancel={ recorder.stop(CaptureState.INTERRUPTED);captureActive.value=false;reviewing.value=false },
                    onReopen={ recorder.reopenLatest() },
                    onExport={ val p=recorder.project; if(p!=null && recorder.state !in listOf("STARTING","RECORDING","STOPPING")) exportDocument.launch("${p.name}.zip") else statusText.value="Stop scanning or reopen a saved project before export" })
            }
        })
        val stage=FrameLayout(this)
        stage.addView(preview)
        stage.addView(ComposeView(this).apply {
            setContent { if (captureActive.value) AimReticle() }
        })
        layout.addView(stage,LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,0,1f))
        setContentView(layout)
        // Explicit debug-only ADB commands support repeatable acceptance on the development build.
        handle(intent)
        if(applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE!=0) {
            commandReceiver=object:android.content.BroadcastReceiver() {
                override fun onReceive(context:android.content.Context,intent:Intent) { command(intent.getStringExtra("capture_command")) }
            }
            val filter=android.content.IntentFilter("io.github.szymonbonkowski.myndhamr.CAPTURE_COMMAND")
            if(android.os.Build.VERSION.SDK_INT>=33) registerReceiver(commandReceiver,filter,"android.permission.DUMP",null,android.content.Context.RECEIVER_EXPORTED)
            else { @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(commandReceiver,filter,"android.permission.DUMP",null) }
        }
    }
    fun startCapture() = startCapture(true)
    private fun startCapture(guided:Boolean) {
        requestedGuided=guided
        if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED) {
            pendingStart=true;requestPermissions(arrayOf(Manifest.permission.CAMERA),100);return
        }
        try {
            if(ArCoreApk.getInstance().requestInstall(this,true)==ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                pendingStart=true;statusText.value="Install Google Play Services for AR, then start scan";return
            }
            recorder.start(guided)
            captureActive.value=recorder.state in listOf("STARTING","RECORDING")
            reviewing.value=false
        } catch(e:Exception) { statusText.value="ARCore startup failed: ${e.message}" }
    }
    override fun onRequestPermissionsResult(requestCode:Int,permissions:Array<String>,grantResults:IntArray) {
        super.onRequestPermissionsResult(requestCode,permissions,grantResults)
        if(requestCode==100 && grantResults.firstOrNull()==PackageManager.PERMISSION_GRANTED && pendingStart) { pendingStart=false;startCapture(requestedGuided) }
    }
    override fun onNewIntent(intent:Intent) { super.onNewIntent(intent);setIntent(intent);handle(intent) }
    private fun handle(intent:Intent) {
        if(applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE==0) return
        if(intent.getStringExtra("capture_command")=="start") preview.postDelayed({ if(foreground && !isFinishing && !isDestroyed)startCapture() },500)
    }
    private fun command(value:String?) {
        when(value) {
            "start" -> if(foreground)startCapture()
            "keyframe" -> recorder.markKeyframe()
            "stop" -> recorder.stop()
            "review" -> { recorder.review();reviewing.value=true }
            "continue" -> { recorder.resumeSelection();reviewing.value=false }
            "cancel" -> { recorder.stop(CaptureState.INTERRUPTED);captureActive.value=false;reviewing.value=false }
            "finish" -> { if(recorder.guide.value.preflight=="BLOCK")recorder.stop(CaptureState.INTERRUPTED) else recorder.stop();captureActive.value=false;reviewing.value=false }
            "export" -> recorder.export()
            "reopen" -> recorder.reopenLatest()
        }
    }
    override fun onResume() { super.onResume();foreground=true;preview.onResume() }
    override fun onPause() {
        // Stop independent capture owners first; pause the preview after asynchronous closure.
        foreground=false
        recorder.stop(CaptureState.INTERRUPTED) { runOnUiThread { if(!foreground)preview.onPause() } }
        super.onPause()
    }
    override fun onDestroy() { commandReceiver?.let(::unregisterReceiver);recorder.destroy();super.onDestroy() }
}
