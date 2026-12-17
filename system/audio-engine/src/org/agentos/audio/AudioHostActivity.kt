// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Activity
import android.os.Bundle
import android.widget.*
import org.agentos.design.TakuButton
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText
import org.agentos.design.TakuTheme

/** Visible device host for an explicitly authorized developer CLI microphone session. */
class AudioHostActivity : Activity() {
    companion object { @Volatile var visible = false }
    private var client: AudioClient? = null
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val colors=TakuTheme.colors(this)
        val space={ value: Float -> TakuTheme.dpInt(this,value) }
        val layout=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(space(TakuSpace.STANDARD),space(TakuSpace.SECTION),space(TakuSpace.STANDARD),space(TakuSpace.STANDARD));setBackgroundColor(colors.backgroundsPrimary) }
        val status=StyledText(this,TakuText.BODY_18).apply { text="Developer audio window\nWhile this window is visible, an authorized CLI can dictate or translate audio from the selected app. Leaving stops the session.";setTextColor(colors.labelsPrimary) }
        layout.addView(status)
        layout.addView(TakuButton(this).apply { hierarchy=TakuButtonHierarchy.PRIMARY;text="Stop and close";setOnClickListener { finish() } },
            LinearLayout.LayoutParams(-1,-2).apply { topMargin=space(TakuSpace.STANDARD) })
        setContentView(layout)
        window.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT,android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        window.setGravity(android.view.Gravity.TOP)
        requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO),1)
        client=AudioClient(this,object : AudioClient.Listener {
            override fun connected() {}
            override fun event(event: String) {}
            override fun failed(message: String) { status.text=message }
        }).also { it.connect() }
    }
    override fun onResume() { super.onResume();visible=true }
    override fun onPause() { visible=false;sendBroadcast(android.content.Intent("org.agentos.audio.HOST_CLOSED").setPackage(packageName));super.onPause() }
    override fun onDestroy() { client?.close();super.onDestroy() }
}
