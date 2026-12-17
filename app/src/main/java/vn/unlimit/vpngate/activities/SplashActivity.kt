package vn.unlimit.vpngate.activities

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.updatePadding
import vn.unlimit.vpngate.databinding.ActivitySplashBinding
import vn.unlimit.vpngate.utils.InsetUtils

@SuppressLint("CustomSplashScreen")
class SplashActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySplashBinding
    private val handler = Handler(Looper.getMainLooper())
    private val goToMainRunnable = Runnable {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)

        binding = ActivitySplashBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val initialLoadingBottom = binding.txtLoadingText.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val insets = InsetUtils.getSystemBarsInsets(windowInsets)
            binding.txtLoadingText.updatePadding(bottom = initialLoadingBottom + insets.bottom)
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.root)

        // Transisi cepat langsung ke MainActivity
        handler.postDelayed(goToMainRunnable, SPLASH_DELAY_MS)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(goToMainRunnable)
    }

    companion object {
        private const val SPLASH_DELAY_MS = 800L
    }
}