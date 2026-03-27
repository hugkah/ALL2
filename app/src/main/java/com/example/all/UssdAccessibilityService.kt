package com.example.all

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.content.Intent
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import android.telecom.TelecomManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle

class UssdAccessibilityService : AccessibilityService() {

    companion object {
        const val TAG = "UssdAccessibilityService"
        const val ACTION_USSD_RESPONSE = "com.example.all.USSD_RESPONSE"
        const val EXTRA_USSD_MESSAGE = "ussd_message"
        const val EXTRA_SIM_SLOT = "extra_sim_slot"

        // Nouvelles constantes pour l'envoi d'USSD
        const val ACTION_SEND_USSD = "com.example.all.ACTION_SEND_USSD"
        const val EXTRA_USSD_CODE = "extra_ussd_code"
        const val EXTRA_TRANSACTION_ID = "extra_transaction_id"
    }

    private var currentUssdCode: String? = null
    private var currentTransactionId: String? = null
    private var currentSimSlot: Int = 1

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        Log.d(TAG, "AccessibilityEvent reçu: ${event.eventType}, Package: ${event.packageName}")

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {

            val packageName = event.packageName?.toString() ?: ""

            // Surveiller les applications de téléphonie et USSD
            if (packageName.startsWith("com.android.phone") ||
                packageName.contains("dialer") ||
                packageName.contains("telephony") ||
                packageName.contains("ussd")) {

                val nodeInfo = event.source ?: rootInActiveWindow
                if (nodeInfo != null) {
                    val ussdMessage = getUssdMessage(nodeInfo)
                    if (ussdMessage.isNotEmpty() && !isUssdInput(ussdMessage)) {
                        Log.d(TAG, "📨 Message USSD détecté: $ussdMessage")
                        broadcastUssdMessage(ussdMessage, currentSimSlot)

                        // Fermer automatiquement la dialog USSD après réception
                        closeUssdDialog()
                    }
                    nodeInfo.recycle()
                }
            }
        }
    }

    private fun getUssdMessage(nodeInfo: AccessibilityNodeInfo): String {
        val stringBuilder = StringBuilder()

        // Parcourir tous les nœuds pour récupérer le texte
        val queue = mutableListOf<AccessibilityNodeInfo>()
        queue.add(nodeInfo)

        while (queue.isNotEmpty()) {
            val current = queue.removeAt(0)

            // Ajouter le texte du nœud courant
            if (current.text != null && current.text.isNotEmpty()) {
                if (stringBuilder.isNotEmpty()) {
                    stringBuilder.append(" ")
                }
                stringBuilder.append(current.text)
            }

            // Ajouter les enfants à la queue
            for (i in 0 until current.childCount) {
                val child = current.getChild(i)
                if (child != null) {
                    queue.add(child)
                }
            }

            // Recycler le nœud courant (sauf le nœud racine)
            if (current != nodeInfo) {
                current.recycle()
            }
        }

        return stringBuilder.toString().trim()
    }

    private fun isUssdInput(message: String): Boolean {
        // Vérifier si le message est une entrée USSD (contient le code USSD)
        return currentUssdCode != null && message.contains(currentUssdCode!!)
    }

    private fun broadcastUssdMessage(message: String, simSlot: Int) {
        try {
            val intent = Intent(ACTION_USSD_RESPONSE)
            intent.putExtra(EXTRA_USSD_MESSAGE, message)
            intent.putExtra(EXTRA_SIM_SLOT, simSlot)
            LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
            Log.d(TAG, "✅ Message USSD broadcasté pour SIM $simSlot: ${message.take(50)}...")
        } catch (e: Exception) {
            Log.e(TAG, "❌ Erreur broadcast USSD: ${e.message}")
        }
    }

    private fun closeUssdDialog() {
        try {
            // Essayer de fermer la dialog USSD en simulant la touche retour
            performGlobalAction(GLOBAL_ACTION_BACK)
            Log.d(TAG, "🔙 Tentative de fermeture de la dialog USSD")

            // Attendre un peu puis refermer au cas où
            Thread.sleep(1000)
            performGlobalAction(GLOBAL_ACTION_BACK)
        } catch (e: Exception) {
            Log.e(TAG, "❌ Erreur fermeture USSD: ${e.message}")
        }
    }

    override fun onInterrupt() {
        Log.d(TAG, "Service d'accessibilité interrompu")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.d(TAG, "✅ Service d'accessibilité connecté")

        // Configurer le service pour surveiller les applications de téléphonie
        val info = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_ALL_MASK
            notificationTimeout = 100
            packageNames = arrayOf(
                "com.android.phone",
                "com.google.android.dialer",
                "com.android.dialer",
                "com.samsung.android.dialer",
                "com.lge.dialer"
            )
        }

        this.serviceInfo = info

        // Démarrer la surveillance des intentions USSD
        setupUssdReceiver()
    }

    private fun setupUssdReceiver() {
        Log.d(TAG, "📞 Récepteur USSD configuré")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "🎯 Commande reçue par le service d'accessibilité")

        intent?.let {
            when (it.action) {
                ACTION_SEND_USSD -> {
                    val ussdCode = it.getStringExtra(EXTRA_USSD_CODE)
                    val simSlot = it.getIntExtra(EXTRA_SIM_SLOT, 1)
                    val transactionId = it.getStringExtra(EXTRA_TRANSACTION_ID)

                    if (ussdCode != null) {
                        Log.d(TAG, "📞 Envoi USSD demandé: $ussdCode sur SIM $simSlot")
                        currentUssdCode = ussdCode
                        currentSimSlot = simSlot
                        currentTransactionId = transactionId

                        sendUssdCode(ussdCode, simSlot)
                    }
                }
            }
        }

        return START_STICKY
    }

    @SuppressLint("NewApi", "MissingPermission")
    private fun sendUssdCode(ussdCode: String, simSlot: Int) {
        try {
            Log.d(TAG, "🚀 Lancement USSD: $ussdCode sur SIM $simSlot")

            // Encoder le code USSD pour l'URI
            val encodedUssd = Uri.encode(ussdCode)
            val ussdUri = "tel:$encodedUssd"

            val callIntent = Intent(Intent.ACTION_CALL).apply {
                data = Uri.parse(ussdUri)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

                // Pour les appareils supportant la sélection de SIM
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    val telecomManager = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                    val phoneAccounts = telecomManager.callCapablePhoneAccounts

                    if (phoneAccounts.size > simSlot - 1) {
                        val phoneAccount = phoneAccounts[simSlot - 1]
                        putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, phoneAccount)
                        Log.d(TAG, "📱 Utilisation du compte téléphone pour SIM $simSlot")
                    }
                }
            }

            startActivity(callIntent)
            Log.d(TAG, "✅ USSD lancé avec succès: $ussdCode")

        } catch (e: Exception) {
            Log.e(TAG, "❌ Erreur lancement USSD: ${e.message}", e)

            // Fallback: essayer avec ACTION_DIAL si CALL échoue
            try {
                val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                    data = Uri.parse("tel:${Uri.encode(ussdCode)}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(dialIntent)
                Log.d(TAG, "🔄 Fallback: USSD lancé via ACTION_DIAL")
            } catch (e2: Exception) {
                Log.e(TAG, "❌ Erreur fallback USSD: ${e2.message}")
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.d(TAG, "🔴 Service d'accessibilité détruit")
    }
}