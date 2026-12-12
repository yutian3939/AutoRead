package com.autoread.ui

import com.autoread.R
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.autoread.core.BuildInfo
/** 关于页：版本、开源协议、免责声明与项目链接。 */
class AboutActivity : DockActivity() {

    private companion object {
        const val PROJECT_URL = "https://github.com/yutian3939/AutoRead"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        findViewById<DockBar>(R.id.dock).select(DockBar.Tab.ABOUT)

        findViewById<TextView>(R.id.text_about_version).text = buildString {
            append("版本 ")
            append(runCatching {
                packageManager.getPackageInfo(packageName, 0).versionName
            }.getOrDefault("?"))
            append(" · ")
            append(BuildInfo.buildTag(this@AboutActivity))
        }

        findViewById<MaterialButton>(R.id.btn_project).setOnClickListener {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PROJECT_URL))) }
                .onFailure { Toast.makeText(this, "没有可用的浏览器", Toast.LENGTH_SHORT).show() }
        }
    }
}
