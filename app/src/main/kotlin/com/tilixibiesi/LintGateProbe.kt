package com.tilixibiesi

import android.widget.TextView

class LintGateProbe {
    fun probe(tv: TextView) {
        tv.text = "hardcoded probe 98765"
    }
}
