package com.autoread

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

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
                Runner.start(context.applicationContext, dry, max)
            }
            ACTION_PARAGRAPH -> {
                Log.i("AutoRead.RunReceiver", "PARAGRAPH")
                ParagraphRunner.start(context.applicationContext)
            }
            ACTION_DIALOGUE -> {
                val dry = intent.getBooleanExtra("dry", false)
                Log.i("AutoRead.RunReceiver", "DIALOGUE dry=$dry")
                DialogueRunner.start(context.applicationContext, dry)
            }
            ACTION_STOP -> {
                Log.i("AutoRead.RunReceiver", "STOP")
                Runner.stop()
            }
            ACTION_END -> {
                Log.i("AutoRead.RunReceiver", "END_PRACTICE")
                DialogueRunner.testEndPractice()
            }
            ACTION_DUMP -> {
                Log.i("AutoRead.RunReceiver", "DUMP")
                DebugDump.dump()
            }
            ACTION_MIC -> {
                Log.i("AutoRead.RunReceiver", "MIC_TEST")
                MicProbe.start(context.applicationContext)
            }
        }
    }

    companion object {
        const val ACTION_RUN = "com.autoread.RUN"
        const val ACTION_STOP = "com.autoread.STOP"
        const val ACTION_DUMP = "com.autoread.DUMP"
        const val ACTION_END = "com.autoread.END_PRACTICE"
        const val ACTION_MIC = "com.autoread.MIC_TEST"
        const val ACTION_DIALOGUE = "com.autoread.DIALOGUE"
        const val ACTION_PARAGRAPH = "com.autoread.PARAGRAPH"
    }
}
