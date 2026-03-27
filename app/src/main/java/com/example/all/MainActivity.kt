package com.example.all

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.ExistingPeriodicWorkPolicy
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private val PERMISSION_REQUEST_CODE = 101
    private lateinit var transactionsContainer: LinearLayout

    private lateinit var statsSuccess: TextView
    private lateinit var statsRefunded: TextView
    private lateinit var statsGains: TextView

    private val transactionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "TRANSACTION_DECRYPTED" -> {
                    val transactionData = intent.getStringExtra("transaction_data")
                    val transactionId = intent.getStringExtra("transaction_id")

                    runOnUiThread {
                        addTransactionToUI(transactionData ?: "Données non disponibles", transactionId ?: "Unknown")
                        Log.d("MainActivity", "✅ Transaction affichée: ${transactionId ?: "Unknown"}")
                    }
                }
                "TRANSACTION_STATUS_UPDATE" -> {
                    val transactionId = intent.getStringExtra("transaction_id")
                    val status = intent.getStringExtra("status")

                    runOnUiThread {
                        updateTransactionStatus(transactionId, status ?: "Statut inconnu")
                    }
                }
                "STATS_UPDATED" -> {
                    val successCount = intent.getIntExtra("successCount", 0)
                    val refundCount = intent.getIntExtra("refundCount", 0)
                    val totalGains = intent.getDoubleExtra("totalGains", 0.0)
                    runOnUiThread {
                        statsSuccess.text = "Réussies: $successCount"
                        statsRefunded.text = "Remboursées: $refundCount"
                        statsGains.text = "Gains (Frais): $totalGains FCFA"
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Initialiser les vues
        transactionsContainer = findViewById(R.id.transactionsContainer)
        statsSuccess = findViewById(R.id.statsSuccess)
        statsRefunded = findViewById(R.id.statsRefunded)
        statsGains = findViewById(R.id.statsGains)

        // Configurer les écouteurs de clic pour les boutons de filtre
        findViewById<Button>(R.id.btnDay).setOnClickListener { requestStats("day") }
        findViewById<Button>(R.id.btnWeek).setOnClickListener { requestStats("week") }
        findViewById<Button>(R.id.btnMonth).setOnClickListener { requestStats("month") }
        findViewById<Button>(R.id.btnYear).setOnClickListener { requestStats("year") }

        // Configurer le texte initial
        addInitialMessage()

        // Enregistrer le BroadcastReceiver
        val filter = IntentFilter().apply {
            addAction("TRANSACTION_DECRYPTED")
            addAction("TRANSACTION_STATUS_UPDATE")
            addAction("STATS_UPDATED")
        }
        LocalBroadcastManager.getInstance(this).registerReceiver(transactionReceiver, filter)

        Log.d("MainActivity", "📱 Activité démarrée - Receiver enregistré")

        requestAllPermissions()
    }

    override fun onDestroy() {
        super.onDestroy()
        LocalBroadcastManager.getInstance(this).unregisterReceiver(transactionReceiver)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE) {
            val allPermissionsGranted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }

            if (allPermissionsGranted) {
                Log.d("MainActivity", "✅ Toutes les permissions accordées")
                startUssdService()
                scheduleServiceCheck() // Planifier le worker

                runOnUiThread {
                    addSystemMessage("""
                        📱 Moniteur de Transactions ALL
                        ✅ Permissions accordées
                        ✅ Service USSD démarré
                        🔄 Écoute des transactions Firebase...
                        
                        📍 Structure écoutée:
                        users/{userId}/transactions/{transactionId}/encryptedData
                        
                        ⏳ En attente des premières données...
                    """.trimIndent())
                }
            } else {
                Log.e("MainActivity", "❌ Permissions refusées")
                runOnUiThread {
                    addSystemMessage("""
                        📱 Moniteur de Transactions ALL
                        ❌ PERMISSIONS REFUSÉES
                        
                        L'application ne peut pas fonctionner sans:
                        • Bluetooth
                        • Appels téléphoniques
                        • État du téléphone
                        
                        🔄 Redémarrez l'application et accordez les permissions.
                    """.trimIndent(), Color.RED)
                }
                Toast.makeText(this, "Permissions requises pour le fonctionnement", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun requestAllPermissions() {
        val bluetoothPermissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN
            )
        }
        val phoneStatePermission = Manifest.permission.READ_PHONE_STATE
        val ussdPermissions = arrayOf(Manifest.permission.CALL_PHONE)
        val foregroundServicePermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            arrayOf(Manifest.permission.FOREGROUND_SERVICE)
        } else {
            emptyArray()
        }

        val allPermissions = bluetoothPermissions + phoneStatePermission + ussdPermissions + foregroundServicePermission

        val missingPermissions = allPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missingPermissions.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missingPermissions.toTypedArray(), PERMISSION_REQUEST_CODE)
        } else {
            Log.d("MainActivity", "✅ Toutes permissions déjà accordées")
            startUssdService()
            scheduleServiceCheck() // Planifier le worker
        }
    }

    private fun startUssdService() {
        try {
            val serviceIntent = Intent(this, UssdService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            Log.d("MainActivity", "✅ Service USSD démarré avec succès")
        } catch (e: Exception) {
            Log.e("MainActivity", "❌ Erreur démarrage service: ${e.message}")
            runOnUiThread {
                addSystemMessage("""
                    📱 Moniteur de Transactions ALL
                    ❌ ERREUR: Service non démarré
                    
                    Erreur: ${e.message}
                    
                    🔄 Redémarrez l'application.
                """.trimIndent(), Color.RED)
            }
        }
    }

    private fun scheduleServiceCheck() {
        val workRequest = PeriodicWorkRequestBuilder<ServiceCheckWorker>(15, TimeUnit.MINUTES)
            .build()

        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "ServiceCheckWorker",
            ExistingPeriodicWorkPolicy.KEEP,
            workRequest
        )
        Log.d("MainActivity", "ServiceCheckWorker a été planifié pour s'exécuter toutes les 15 minutes.")
    }

    // ==================== FONCTIONS UI ====================

    private fun requestStats(period: String) {
        val intent = Intent("GET_STATS")
        intent.putExtra("period", period)
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
        Toast.makeText(this, "Demande de statistiques pour: $period", Toast.LENGTH_SHORT).show()
    }

    private fun addInitialMessage() {
        addSystemMessage("""
            📱 Moniteur de Transactions ALL
            🔄 Initialisation en cours...
            
            📍 Le service écoute:
            • users/{userId}/transactions/{transactionId}
            • Données chiffrées avec AES
            
            ⏳ Chargement des permissions...
        """.trimIndent())
    }

    private fun addSystemMessage(message: String, color: Int = Color.WHITE) {
        val textView = createTextView(message, color, 14f, Typeface.NORMAL)
        textView.setPadding(0, 0, 0, 32.dpToPx())
        transactionsContainer.addView(textView, 0)
    }

    private fun addTransactionToUI(transactionData: String, transactionId: String) {
        val currentTime = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

        val formattedMessage = """
            $transactionData
            ⏰ $currentTime
            ──────────────────────────
        """.trimIndent()

        val textView = createTextView(formattedMessage, Color.WHITE, 12f, Typeface.NORMAL)
        textView.setPadding(0, 0, 0, 24.dpToPx())

        // Ajouter en haut
        transactionsContainer.addView(textView, 0)

        // Limiter à 15 transactions maximum
        if (transactionsContainer.childCount > 15) {
            transactionsContainer.removeViewAt(transactionsContainer.childCount - 1)
        }
    }

    private fun updateTransactionStatus(transactionId: String?, status: String) {
        if (transactionId == null) return

        // Chercher la transaction par son ID dans les TextViews existants
        for (i in 0 until transactionsContainer.childCount) {
            val view = transactionsContainer.getChildAt(i) as? TextView
            val text = view?.text?.toString()

            if (text?.contains(transactionId) == true) {
                // Mettre à jour le statut
                val lines = text.split("\n").toMutableList()
                for (j in lines.indices) {
                    if (lines[j].startsWith("Statut:")) {
                        lines[j] = "Statut: $status"
                        break
                    }
                }
                val updatedText = lines.joinToString("\n")
                view.text = updatedText

                // Changer la couleur selon le statut
                when {
                    status.contains("✅") || status.contains("succès", ignoreCase = true) ->
                        view.setTextColor(Color.GREEN)
                    status.contains("❌") || status.contains("échec", ignoreCase = true) ->
                        view.setTextColor(Color.RED)
                    else ->
                        view.setTextColor(Color.YELLOW)
                }
                break
            }
        }
    }

    private fun createTextView(text: String, color: Int, textSize: Float, typeface: Int): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSize)
            setTypeface(null, typeface)
            setLineSpacing(1.2f, 1.2f)
            gravity = Gravity.START
        }
    }

    private fun Int.dpToPx(): Int = (this * resources.displayMetrics.density).toInt()
}