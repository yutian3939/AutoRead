package com.autoread.service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.autoread.a11y.A11yProbe
import com.autoread.a11y.A11yTreeDump
import com.autoread.audio.MicProbe
import com.autoread.audio.VirtualMic
import com.autoread.task.DialogueRunner
import com.autoread.task.ParagraphRunner
import com.autoread.task.WordRunner
/**
 * 通过 adb / 其它 App 触发运行：
 *   adb shell am broadcast -a com.autoread.RUN --ez dry false --ei max 3
 *   adb shell am broadcast -a com.autoread.STOP
 */
class RunReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_RUN -> {
                val dry = intent.getBooleanExtra("dry", false)
                val max = intent.getIntExtra("max", 0)
                Log.i("AutoRead.RunReceiver", "RUN dry=$dry max=$max")
                WordRunner.start(context.applicationContext, dry, max)
            }
            ACTION_PARAGRAPH -> {
                val dry = intent.getBooleanExtra("dry", false)
                Log.i("AutoRead.RunReceiver", "PARAGRAPH dry=$dry")
                ParagraphRunner.start(context.applicationContext, dry)
            }
            ACTION_DIALOGUE -> {
                val dry = intent.getBooleanExtra("dry", false)
                Log.i("AutoRead.RunReceiver", "DIALOGUE dry=$dry")
                DialogueRunner.start(context.applicationContext, dry)
            }
            ACTION_STOP -> {
                Log.i("AutoRead.RunReceiver", "STOP")
                WordRunner.stop()
            }
            ACTION_END -> {
                Log.i("AutoRead.RunReceiver", "END_PRACTICE")
                DialogueRunner.testEndPractice()
            }
            ACTION_DUMP -> {
                Log.i("AutoRead.RunReceiver", "DUMP")
                A11yTreeDump.dump()
            }
            ACTION_MIC -> {
                val watch = intent.getIntExtra("watchSeconds", 0)
                val force = intent.getBooleanExtra("forceRedeploy", false)
                Log.i("AutoRead.RunReceiver", "MIC_TEST watchSeconds=$watch forceRedeploy=$force")
                MicProbe.start(context.applicationContext, watch, force)
            }
            ACTION_MIC_WIDE -> {
                val on = intent.getBooleanExtra("on", true)
                Log.i("AutoRead.RunReceiver", "MIC_WIDE on=$on")
                VirtualMic.setWideSources(context.applicationContext, on)
            }
            ACTION_A11Y_PROBE -> {
                val gestures = intent.getBooleanExtra("gestures", false)
                val pkg = intent.getStringExtra("pkg")
                Log.i("AutoRead.RunReceiver", "A11Y_PROBE gestures=$gestures pkg=$pkg")
                val tapX = intent.getIntExtra("tapX", -1)
                val tapY = intent.getIntExtra("tapY", -1)
                val findText = intent.getStringExtra("findText")
                if (!findText.isNullOrBlank()) {
                    A11yProbe.nodeProbe(context.applicationContext, findText)
                } else if (tapX >= 0 && tapY >= 0) {
                    A11yProbe.tapProbe(
                        context.applicationContext, tapX, tapY,
                        intent.getStringExtra("verifyText")
                    )
                } else {
                    A11yProbe.run(context.applicationContext, gestures, pkg)
                }
            }
        }
    }

    companion object {
        const val ACTION_RUN = "com.autoread.RUN"
        const val ACTION_STOP = "com.autoread.STOP"
        const val ACTION_DUMP = "com.autoread.DUMP"
        const val ACTION_END = "com.autoread.END_PRACTICE"
        const val ACTION_MIC = "com.autoread.MIC_TEST"
        const val ACTION_MIC_WIDE = "com.autoread.MIC_WIDE"
        const val ACTION_DIALOGUE = "com.autoread.DIALOGUE"
        const val ACTION_PARAGRAPH = "com.autoread.PARAGRAPH"
        const val ACTION_A11Y_PROBE = "com.autoread.A11Y_PROBE"
    }
}
