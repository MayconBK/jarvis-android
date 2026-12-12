package com.jarvis.app

import android.app.Application

class JarvisApp : Application() {
    val agent: Agent by lazy { Agent(this) }
}
