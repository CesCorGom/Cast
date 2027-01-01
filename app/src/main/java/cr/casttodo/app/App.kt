package cr.casttodo.app

import android.app.Application

class App : Application() {
    lateinit var player: CastPlayer
        private set

    override fun onCreate() {
        super.onCreate()
        player = CastPlayer(this)
    }
}
