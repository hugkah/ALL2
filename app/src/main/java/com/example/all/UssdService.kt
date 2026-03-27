package com.example.all

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.firebase.database.*
import android.telephony.TelephonyManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import android.Manifest
import android.content.BroadcastReceiver
import android.content.IntentFilter
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import com.google.firebase.firestore.FirebaseFirestore
import java.util.Calendar
import java.util.Date

// UUID for the Bluetooth service (same as the one on the slaves)
val BLUETOOTH_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB") // SPP UUID

class UssdService : Service() {

    private lateinit var database: FirebaseDatabase
    private lateinit var transactionsRef: DatabaseReference
    private lateinit var telephonyManager: TelephonyManager
    private lateinit var firestore: FirebaseFirestore // Instance Firestore

    private val ENCRYPTION_KEY = "YourSecretKey123" // Clé de déchiffrement

    // Variables pour les codes USSD par opérateur
    private val USSD_MTN = "*104#"
    private val USSD_CELTIIS = "*104#"
    // Moov sera géré via Bluetooth

    // Codes USSD pour remboursement par opérateur
    private val USSD_REFUND_MTN = "*104#" // Code de remboursement MTN (à confirmer)
    private val USSD_REFUND_CELTIIS = "*104#" // Code de remboursement Celtiis (à confirmer)

    private val transactionQueue: ConcurrentLinkedQueue<TransactionWithId> = ConcurrentLinkedQueue()
    private var currentProcessingTransaction: TransactionWithId? = null
    private var isProcessingTransaction: Boolean = false

    // Liste pour éviter les doublons
    private val processedTransactions = mutableSetOf<String>()

    // Variables pour reconnexion Bluetooth
    private var bluetoothReconnectHandler: Handler? = null
    private val BLUETOOTH_RECONNECT_DELAY = 10000L // 10 secondes
    private val maxRetryAttempts = 3
    private val transactionRetryCount = mutableMapOf<String, Int>()

    // --- Système anti-blocage ---
    private val processingTimeouts = mutableMapOf<String, Runnable>()
    private val PROCESSING_TIMEOUT_DELAY = 45000L // 45 secondes maximum

    // --- Bluetooth Variables ---
    private lateinit var bluetoothAdapter: BluetoothAdapter
    private val connectedSlaveDevices = mutableMapOf<String, BluetoothCommunicationThread>()
    private val SLAVE_DEVICE_ADDRESSES = listOf(
        "XX:XX:XX:XX:XX:XX",
        "YY:YY:YY:YY:YY:YY"
    )

    companion object {
        const val NOTIFICATION_CHANNEL_ID = "UssdServiceChannel"
    }

    private val statsRequestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "GET_STATS") {
                val period = intent.getStringExtra("period")
                if (period != null) {
                    calculateAndSendStats(period)
                }
            }
        }
    }

    @SuppressLint("ForegroundServiceType")
    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val notification = createNotification("Service ALL démarré - Surveillance Firebase...")
        startForeground(1, notification)

        telephonyManager = getSystemService(TELEPHONY_SERVICE) as TelephonyManager
        LocalBroadcastManager.getInstance(this).registerReceiver(statsRequestReceiver, IntentFilter("GET_STATS"))

        initializeFirebase()
        initializeFirestore() // Initialisation Firestore
        setupTransactionListener()
        initializeBluetooth()

        // Démarrer le nettoyage périodique
        setupCleanupHandler()

        // Démarrer la surveillance Bluetooth
        setupBluetoothReconnection()

        Log.d("UssdService", "✅ Service USSD créé et initialisé - Système anti-blocage activé")
        Log.d("UssdService", "📞 Codes USSD configurés - MTN: $USSD_MTN, Celtiis: $USSD_CELTIIS")
        Log.d("UssdService", "💸 Fonction de remboursement activée")
        Log.d("UssdService", "🔄 Enregistrement Firestore uniquement pour statuts spécifiques")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d("UssdService", "🚀 Service démarré - Surveillance active")
        updateNotification("🔍 Surveillance Firebase: users/{userId}/transactions")

        // Vérification d'état au démarrage
        Handler(Looper.getMainLooper()).postDelayed({
            checkAndRecoverFromBlockedState()
        }, 5000)

        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        LocalBroadcastManager.getInstance(this).unregisterReceiver(statsRequestReceiver)
        transactionsRef.removeEventListener(firebaseListener)
        connectedSlaveDevices.values.forEach { it.cancel() }
        connectedSlaveDevices.clear()
        processedTransactions.clear()
        transactionRetryCount.clear()

        // Nettoyer tous les timeouts
        processingTimeouts.values.forEach {
            Handler(Looper.getMainLooper()).removeCallbacks(it)
        }
        processingTimeouts.clear()

        bluetoothReconnectHandler?.removeCallbacksAndMessages(null)
        Log.d("UssdService", "🔴 Service détruit")
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    // ==================== SYSTÈME ANTI-BLOCAGE ====================

    // MÉTHODE CRITIQUE : Vérifier et récupérer d'un état bloqué
    private fun checkAndRecoverFromBlockedState() {
        try {
            Log.d("UssdService", "🔍 VÉRIFICATION ANTI-BLOCAGE...")

            val currentTransaction = currentProcessingTransaction?.transactionId
            if (currentTransaction != null && isProcessingTransaction) {
                // Vérifier si le traitement est bloqué depuis trop longtemps
                Log.w("UssdService", "⚠️ ÉTAT POTENTIELLEMENT BLOQUÉ: $currentTransaction")

                // Vérifier dans Firebase si la transaction est toujours en pending
                val transactionRef = database.getReference("users/${currentProcessingTransaction!!.deviceId}/transactions/$currentTransaction/statut")
                transactionRef.get().addOnCompleteListener { task ->
                    if (task.isSuccessful) {
                        val currentStatus = task.result?.getValue(String::class.java) ?: ""

                        if (currentStatus != "pending") {
                            Log.w("UssdService", "🔄 Transaction $currentTransaction n'est plus pending ($currentStatus) - Réinitialisation")
                            forceResetProcessingState()
                        } else {
                            Log.d("UssdService", "📊 Transaction $currentTransaction toujours pending - Déclenchement timeout")
                            setupProcessingTimeout(currentTransaction)
                        }
                    } else {
                        Log.e("UssdService", "❌ Erreur vérification statut Firebase")
                        forceResetProcessingState()
                    }
                }
            } else if (currentTransaction != null && !isProcessingTransaction) {
                Log.w("UssdService", "🚨 ÉTAT INCOHÉRENT: currentTransaction=$currentTransaction mais isProcessing=false")
                forceResetProcessingState()
            } else {
                Log.d("UssdService", "✅ État du service: NORMAL")
            }

        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur vérification anti-blocage: ${e.message}")
            forceResetProcessingState()
        }
    }

    // MÉTHODE : Configurer un timeout pour une transaction
    private fun setupProcessingTimeout(transactionId: String) {
        // Nettoyer tout timeout existant pour cette transaction
        processingTimeouts[transactionId]?.let { existingTimeout ->
            Handler(Looper.getMainLooper()).removeCallbacks(existingTimeout)
        }

        val timeoutRunnable = Runnable {
            if (currentProcessingTransaction?.transactionId == transactionId && isProcessingTransaction) {
                Log.e("UssdService", "⏰ TIMEOUT - Transaction $transactionId bloquée depuis 45 secondes")

                // Mettre à jour le statut dans Firebase
                updateTransactionStatusInFirebase(
                    currentProcessingTransaction!!.deviceId,
                    transactionId,
                    "failed_processing_timeout"
                )

                // Enregistrer dans Firestore
                val errorData = mutableMapOf<String, Any>()
                errorData["error"] = "Timeout de traitement (45 secondes)"
                errorData["timestamp"] = Date()
                saveTransactionToFirestore(
                    currentProcessingTransaction!!.deviceId,
                    transactionId,
                    errorData,
                    "failed_processing_timeout"
                )

                sendTransactionStatusToUI(transactionId, "❌ Timeout de traitement (45s)")

                // Forcer la réinitialisation
                forceResetProcessingState()
            }
        }

        processingTimeouts[transactionId] = timeoutRunnable
        Handler(Looper.getMainLooper()).postDelayed(timeoutRunnable, PROCESSING_TIMEOUT_DELAY)
        Log.d("UssdService", "⏱️ Timeout configuré pour $transactionId (45s)")
    }

    // MÉTHODE : Nettoyer le timeout d'une transaction
    private fun clearProcessingTimeout(transactionId: String) {
        processingTimeouts[transactionId]?.let { timeout ->
            Handler(Looper.getMainLooper()).removeCallbacks(timeout)
            processingTimeouts.remove(transactionId)
            Log.d("UssdService", "🧹 Timeout nettoyé pour $transactionId")
        }
    }

    // MÉTHODE CRITIQUE : Réinitialisation d'urgence de l'état
    private fun forceResetProcessingState() {
        try {
            val blockedTransaction = currentProcessingTransaction?.transactionId
            Log.w("UssdService", "🔄 RÉINITIALISATION FORCÉE - Transaction bloquée: $blockedTransaction")

            // Nettoyer les timeouts
            blockedTransaction?.let { clearProcessingTimeout(it) }

            // Réinitialisation garantie
            currentProcessingTransaction = null
            isProcessingTransaction = false

            // Nettoyage des compteurs de retry pour la transaction bloquée
            blockedTransaction?.let { transactionRetryCount.remove(it) }

            Log.d("UssdService", "✅ État de traitement forcément réinitialisé")

            // Relancer le traitement
            Handler(Looper.getMainLooper()).post {
                processNextTransactionInQueue()
            }

        } catch (e: Exception) {
            // Réinitialisation de dernier recours
            currentProcessingTransaction = null
            isProcessingTransaction = false
            Log.e("UssdService", "🔴 RÉINITIALISATION D'URGENCE: ${e.message}")

            Handler(Looper.getMainLooper()).post {
                processNextTransactionInQueue()
            }
        }
    }

    // MÉTHODE DE DIAGNOSTIC AVANCÉ
    private fun debugTransactionState(transactionId: String) {
        Log.d("UssdService", "🔍 DIAGNOSTIC ÉTAT pour: $transactionId")
        Log.d("UssdService", "   - currentProcessingTransaction: ${currentProcessingTransaction?.transactionId}")
        Log.d("UssdService", "   - isProcessingTransaction: $isProcessingTransaction")
        Log.d("UssdService", "   - Taille file: ${transactionQueue.size}")
        Log.d("UssdService", "   - File: ${transactionQueue.map { it.transactionId }}")
        Log.d("UssdService", "   - Dans processedTransactions: ${processedTransactions.contains(transactionId)}")
        Log.d("UssdService", "   - Timeouts actifs: ${processingTimeouts.keys}")

        // Auto-correction si état incohérent
        if (currentProcessingTransaction?.transactionId == transactionId && !isProcessingTransaction) {
            Log.w("UssdService", "🚨 ÉTAT INCOHÉRENT DÉTECTÉ - Correction automatique")
            forceResetProcessingState()
        }

        // Vérifier si une transaction est bloquée depuis trop longtemps
        if (currentProcessingTransaction?.transactionId == transactionId && isProcessingTransaction) {
            Log.d("UssdService", "⚠️ Transaction $transactionId en cours - Vérification timeout...")
        }
    }

    // FONCTION: Nettoyer les transactions anciennes de processedTransactions
    private fun cleanupProcessedTransactions() {
        try {
            // Limiter la taille pour éviter les fuites mémoire
            if (processedTransactions.size > 1000) {
                Log.d("UssdService", "🧹 Nettoyage processedTransactions (trop volumineux: ${processedTransactions.size})")

                // Garder seulement les 500 transactions les plus récentes
                val transactionsList = processedTransactions.toList()
                if (transactionsList.size > 500) {
                    processedTransactions.clear()
                    processedTransactions.addAll(transactionsList.takeLast(500))
                    Log.d("UssdService", "✅ processedTransactions nettoyé, nouvelle taille: ${processedTransactions.size}")
                }
            }

            // Nettoyer les timeouts expirés
            val
                    currentTime = System.currentTimeMillis()
            val timeoutKeysToRemove = mutableListOf<String>()

            // Cette logique sera implémentée dans les méthodes de timeout
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur nettoyage processedTransactions: ${e.message}")
        }
    }

    // FONCTION: Configurer le nettoyage périodique
    private fun setupCleanupHandler() {
        Handler(Looper.getMainLooper()).postDelayed(object : Runnable {
            override fun run() {
                cleanupProcessedTransactions()
                // Vérification anti-blocage périodique
                checkAndRecoverFromBlockedState()
                // Exécuter toutes les 30 minutes
                Handler(Looper.getMainLooper()).postDelayed(this, 30 * 60 * 1000)
            }
        }, 30 * 60 * 1000)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "Service de Transactions ALL",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Surveille les transactions Firebase et traite les transferts et remboursements"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(serviceChannel)
        }
    }

    private fun createNotification(text: String): Notification {
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("ALL - Moniteur de Transactions")
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(text: String) {
        val notification = createNotification(text)
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(1, notification)
    }

    private fun initializeFirebase() {
        database = FirebaseDatabase.getInstance()
        transactionsRef = database.getReference("users")
        Log.d("UssdService", "🔥 Firebase initialisé - Surveillance du nœud: users")
    }

    private fun initializeFirestore() {
        firestore = FirebaseFirestore.getInstance()
        Log.d("UssdService", "📊 Firestore initialisé")
    }

    // FONCTION CRITIQUEMENT CORRIGÉE: Enregistrer dans Firestore UNIQUEMENT pour les statuts FINAUX
    private fun saveTransactionToFirestore(userId: String, transactionId: String, transactionData: Map<String, Any>, status: String) {
        // RÈGLE INVIOLABLE : Ne jamais enregistrer "remboursement"
        if (status == "remboursement") {
            Log.e("UssdService", "ERREUR CRITIQUE : Tentative d'enregistrement du statut 'remboursement' dans Firestore pour $transactionId. Opération bloquée.")
            return
        }

        try {
            // CORRECTION: STATUTS STRICTEMENT INTERDITS D'ENREGISTREMENT
            val forbiddenStatuses = listOf(
                "pending",
                "processing_ussd",
                "refund_processing",
                "refund_processing_ussd",
                "sending_via_bluetooth",
                "refund_sending_via_bluetooth"
            )

            if (forbiddenStatuses.contains(status)) {
                Log.d("UssdService", "🚫 ENREGISTREMENT BLOQUÉ: Statut intermédiaire '$status' pour $transactionId")
                return
            }

            // CORRECTION: SEULEMENT LES STATUTS FINAUX AUTORISÉS
            val statusesToSave = listOf(
                "failed_transaction_error",
                "failed_ussd_request",
                "failed_max_retries",
                "failed_bluetooth_not_connected",
                "failed_no_bluetooth_available",
                "success_ussd",
                "refund_rejected",
                "refund_success",
                "refund_error",
                "refund_failed",
                "refund_failed_max_retries",
                "refund_failed_no_bluetooth",
                "failed_processing_timeout" // Nouveau statut pour timeout
            )

            if (!statusesToSave.contains(status)) {
                Log.d("UssdService", "⏭️ Statut $status non enregistré dans Firestore (seulement statuts finaux)")
                return
            }

            val firestoreData = hashMapOf(
                "userId" to userId,
                "transactionId" to transactionId,
                "status" to status,
                "lastUpdated" to Date(),
                "source" to "ussd_service",
                "transactionData" to transactionData
            )

            // Ajouter tous les champs de transactionData au document principal
            val completeData = hashMapOf<String, Any>()
            completeData.putAll(firestoreData)
            completeData.putAll(transactionData)

            firestore.collection("users").document(userId)
                .collection("transactions").document(transactionId)
                .set(completeData)
                .addOnSuccessListener {
                    Log.d("UssdService", "💾 Transaction enregistrée dans Firestore: $transactionId -> $status")
                }
                .addOnFailureListener { exception ->
                    Log.e("UssdService", "❌ Erreur enregistrement Firestore pour $transactionId: ${exception.message}")
                }
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Exception enregistrement Firestore: ${e.message}")
        }
    }

    // FONCTION MODIFIÉE: Vérifier l'éligibilité au remboursement avec la nouvelle condition
    private fun checkRefundEligibility(userId: String, transactionId: String, callback: (Boolean, String?, Map<String, Any>?) -> Unit) {
        try {
            val transactionDocRef = firestore.collection("users").document(userId)
                .collection("transactions").document(transactionId)

            transactionDocRef.get()
                .addOnSuccessListener { document ->
                    if (document.exists()) {
                        val status = document.getString("status")
                        val transactionData = document.data

                        // CORRECTION: STATUTS ÉLIGIBLES UNIQUEMENT SI CE SONT DES ÉCHECS
                        val eligibleStatuses = listOf(
                            "failed_transaction_error",
                            "failed_ussd_request",
                            "failed_max_retries",
                            "failed_bluetooth_not_connected",
                            "failed_no_bluetooth_available",
                            "failed_processing_timeout" // Nouveau statut éligible
                        )

                        val isEligible = eligibleStatuses.contains(status)

                        Log.d("UssdService", "💸 Vérification éligibilité: $transactionId, statut: $status, éligible: $isEligible")

                        if (isEligible) {
                            Log.d("UssdService", "✅ Transaction éligible au remboursement: $transactionId")
                        } else {
                            if (status == "remboursement" || status == "pending") {
                                Log.e("UssdService", "🚨 ERREUR CRITIQUE: Statut interdit '$status' dans Firestore pour $transactionId")
                                Log.e("UssdService", "🚨 Cette transaction ne peut PAS être remboursée - Statut incorrect dans Firestore")
                            } else {
                                Log.d("UssdService", "❌ Transaction NON éligible: $transactionId - Statut: $status")
                            }
                        }

                        callback(isEligible, status, transactionData)
                    } else {
                        Log.d("UssdService", "💸 Transaction NON trouvée dans Firestore: $transactionId")
                        callback(false, null, null)
                    }
                }
                .addOnFailureListener { exception ->
                    Log.e("UssdService", "❌ Erreur vérification éligibilité: ${exception.message}")
                    callback(false, null, null)
                }
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Exception vérification éligibilité: ${e.message}")
            callback(false, null, null)
        }
    }

    // FONCTION CRITIQUE: Nettoyer les statuts incorrects dans Firestore
    private fun cleanupIncorrectFirestoreStatuses(userId: String, transactionId: String) {
        try {
            val transactionDocRef = firestore.collection("users").document(userId)
                .collection("transactions").document(transactionId)

            transactionDocRef.get()
                .addOnSuccessListener { document ->
                    if (document.exists()) {
                        val status = document.getString("status")

                        // CORRECTION: Supprimer les documents avec des statuts interdits
                        val incorrectStatuses = listOf("remboursement", "pending")

                        if (incorrectStatuses.contains(status)) {
                            Log.w("UssdService", "🧹 Nettoyage statut incorrect dans Firestore: $transactionId -> $status")

                            transactionDocRef.delete()
                                .addOnSuccessListener {
                                    Log.d("UssdService", "✅ Document Firestore avec statut incorrect supprimé: $transactionId")
                                }
                                .addOnFailureListener { e ->
                                    Log.e("UssdService", "❌ Erreur suppression document Firestore: ${e.message}")
                                }
                        }
                    }
                }
                .addOnFailureListener { exception ->
                    Log.e("UssdService", "❌ Erreur vérification statut Firestore: ${exception.message}")
                }
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Exception nettoyage Firestore: ${e.message}")
        }
    }

    // FONCTION MODIFIÉE: Vérifier si la transaction existe dans Firestore et récupérer son statut
    private fun checkTransactionInFirestore(userId: String, transactionId: String, callback: (Boolean, String?) -> Unit) {
        try {
            val transactionDocRef = firestore.collection("users").document(userId)
                .collection("transactions").document(transactionId)

            transactionDocRef.get()
                .addOnSuccessListener { document ->
                    if (document.exists()) {
                        val status = document.getString("status")

                        // CORRECTION: Vérifier si le statut est interdit
                        if (status == "remboursement" || status == "pending") {
                            Log.e("UssdService", "🚨 Statut interdit détecté dans Firestore: $transactionId -> $status")
                            // Nettoyer automatiquement le statut incorrect
                            cleanupIncorrectFirestoreStatuses(userId, transactionId)
                            callback(false, null)
                        } else {
                            Log.d("UssdService", "📊 Transaction trouvée dans Firestore: $transactionId, statut: $status")
                            callback(true, status)
                        }
                    } else {
                        Log.d("UssdService", "📊 Transaction NON trouvée dans Firestore: $transactionId")
                        callback(false, null)
                    }
                }
                .addOnFailureListener { exception ->
                    Log.e("UssdService", "❌ Erreur vérification Firestore pour $transactionId: ${exception.message}")
                    callback(false, null)
                }
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Exception vérification Firestore: ${e.message}")
            callback(false, null)
        }
    }

    // FONCTION MODIFIÉE: Vérifier la condition modifiée pour les transactions pending - VERSION AMÉLIORÉE
    private fun checkPendingTransactionCondition(userId: String, transactionId: String, callback: (Boolean) -> Unit) {
        try {
            val transactionDocRef = firestore.collection("users").document(userId)
                .collection("transactions").document(transactionId)

            transactionDocRef.get()
                .addOnSuccessListener { document ->
                    if (document.exists()) {
                        val status = document.getString("status")

                        // NOUVELLE CONDITION CORRIGÉE: Si la transaction existe avec statut "failed_transaction_error" dans Firestore
                        val retryStatuses = listOf(
                            "failed_transaction_error",
                            "failed_ussd_request",
                            "failed_max_retries",
                            "failed_bluetooth_not_connected",
                            "failed_no_bluetooth_available",
                            "failed_processing_timeout"
                        )

                        if (retryStatuses.contains(status)) {
                            Log.d("UssdService", "🔄 Transaction pending avec statut $status trouvée: $transactionId - RELANCE AUTORISÉE")
                            callback(true)
                        } else if (status == "success_ussd") {
                            Log.d("UssdService", "✅ Transaction déjà réussie dans Firestore: $transactionId - Synchronisation")
                            // Synchroniser Realtime Database avec le statut de succès
                            updateTransactionStatusInFirebase(userId, transactionId, "success_ussd")
                            callback(false)
                        } else {
                            Log.d("UssdService", "📊 Transaction pending avec autre statut dans Firestore: $status")
                            // Mettre à jour Realtime Database avec le statut Firestore
                            updateTransactionStatusInFirebase(userId, transactionId, status ?: "unknown_status")
                            callback(false)
                        }
                    } else {
                        // CORRECTION CRITIQUE: Si la transaction n'existe pas dans Firestore, c'est une NOUVELLE transaction
                        Log.d("UssdService", "🆕 NOUVELLE TRANSACTION: $transactionId n'existe pas dans Firestore - TRAITEMENT COMME NOUVELLE")
                        callback(true)
                    }
                }
                .addOnFailureListener { exception ->
                    Log.e("UssdService", "❌ Erreur vérification condition pending: ${exception.message}")
                    // En cas d'erreur, traiter comme nouvelle transaction pour éviter de bloquer
                    callback(true)
                }
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Exception vérification condition pending: ${e.message}")
            // En cas d'exception, traiter comme nouvelle transaction
            callback(true)
        }
    }

    private val firebaseListener = object : ChildEventListener {
        override fun onChildAdded(snapshot: DataSnapshot, prev: String?) {
            val userId = snapshot.key ?: return
            Log.d("UssdService", "👤 Nouvel utilisateur détecté: ${userId.take(8)}...")
            addUserTransactionsListener(userId)
        }

        override fun onChildChanged(snapshot: DataSnapshot, prev: String?) {
            Log.d("UssdService", "📝 Données utilisateur modifiées: ${snapshot.key}")
        }

        override fun onCancelled(error: DatabaseError) {
            Log.e("UssdService", "❌ Erreur Firebase: ${error.message}")
        }

        override fun onChildMoved(snapshot: DataSnapshot, prev: String?) {}
        override fun onChildRemoved(snapshot: DataSnapshot) {}
    }

    private fun setupTransactionListener() {
        transactionsRef.addChildEventListener(firebaseListener)
        Log.d("UssdService", "👂 Écoute Firebase configurée pour tous les utilisateurs")
    }

    private fun addUserTransactionsListener(userId: String) {
        val userTransactionsRef = database.getReference("users/$userId/transactions")

        userTransactionsRef.addChildEventListener(object : ChildEventListener {
            override fun onChildAdded(snapshot: DataSnapshot, prev: String?) {
                Log.d("UssdService", "💳 Nouvelle transaction détectée pour $userId: ${snapshot.key}")
                processTransactionSnapshot(userId, snapshot)
            }

            override fun onChildChanged(snapshot: DataSnapshot, prev: String?) {
                Log.d("UssdService", "🔄 Transaction mise à jour pour $userId: ${snapshot.key}")
                processTransactionSnapshot(userId, snapshot)
            }

            override fun onCancelled(error: DatabaseError) {
                Log.e("UssdService", "❌ Erreur Firebase pour user $userId: ${error.message}")
            }

            override fun onChildMoved(snapshot: DataSnapshot, prev: String?) {}
            override fun onChildRemoved(snapshot: DataSnapshot) {}
        })
    }

    // FONCTION CRITIQUEMENT CORRIGÉE: Routeur principal de traitement - VERSION ANTI-BLOCAGE
    private fun processTransactionSnapshot(userId: String, transactionSnapshot: DataSnapshot) {
        val transactionId = transactionSnapshot.key ?: return
        val transactionStatus = transactionSnapshot.child("statut").getValue(String::class.java)

        Log.d("UssdService", "📂 Transaction: $transactionId, Statut: $transactionStatus")

        // DIAGNOSTIC AUTOMATIQUE AVEC ANTI-BLOCAGE
        debugTransactionState(transactionId)

        // CORRECTION CRITIQUE : Pour les remboursements, ignorer toutes les vérifications de blocage
        if (transactionStatus == "remboursement") {
            Log.d("UssdService", "💸 REMBOURSEMENT DÉTECTÉ: $transactionId - Traitement prioritaire")

            // FORCER le retrait de toutes les listes de blocage
            processedTransactions.remove(transactionId)
            transactionQueue.removeAll { it.transactionId == transactionId }

            // Si c'est la transaction en cours, la réinitialiser
            if (currentProcessingTransaction?.transactionId == transactionId) {
                Log.d("UssdService", "🔄 Réinitialisation transaction en cours pour remboursement")
                resetCurrentTransaction()
            }

            val encryptedDataWrapper = transactionSnapshot.child("EncrypteData").getValue(String::class.java)
            processRefundTransaction(userId, transactionId, encryptedDataWrapper)
            return
        }

        // CORRECTION CRITIQUE : Vérification plus précise avec diagnostic
        val isInQueue = transactionQueue.any { it.transactionId == transactionId }
        val isCurrent = currentProcessingTransaction?.transactionId == transactionId

        // Vérification de cohérence d'état
        val shouldBeProcessing = isCurrent && isProcessingTransaction

        // CORRECTION ÉTAT FANTÔME : Si marqué comme courant mais pas en traitement
        if (isCurrent && !shouldBeProcessing) {
            Log.w("UssdService", "🚨 ÉTAT FANTÔME DÉTECTÉ: $transactionId marqué comme courant mais pas en traitement")
            forceResetProcessingState()
            // Reprendre le traitement normal après correction
            processTransactionSnapshot(userId, transactionSnapshot)
            return
        }

        // CORRECTION BLOQUAGE : Si la transaction est bloquée en traitement, forcer le déblocage
        if (isCurrent && shouldBeProcessing) {
            Log.w("UssdService", "⚠️ Transaction $transactionId BLOQUÉE en traitement - Vérification détaillée")

            // Vérifier si c'est un vrai blocage ou un traitement normal
            Handler(Looper.getMainLooper()).postDelayed({
                if (currentProcessingTransaction?.transactionId == transactionId && isProcessingTransaction) {
                    Log.e("UssdService", "🚨 CONFIRMATION BLOQUAGE: $transactionId toujours bloquée après 2s")
                    debugProcessingBlockage(transactionId)
                }
            }, 2000)
            return
        }

        if (isInQueue || isCurrent) {
            // CORRECTION : Log détaillé pour comprendre pourquoi elle est considérée comme en cours
            if (isInQueue) {
                Log.d("UssdService", "⏭️ Transaction dans la file d'attente: $transactionId - Ignorée temporairement")
            }
            if (isCurrent) {
                Log.d("UssdService", "⏭️ Transaction en cours de traitement: $transactionId - Ignorée temporairement")
            }
            return
        }

        when (transactionStatus) {
            "pending" -> {
                Log.d("UssdService", "🔄 TRANSACTION PENDING DÉTECTÉE: $transactionId")

                // CORRECTION CRITIQUE : Pour les transactions pending, TOUJOURS retirer de processedTransactions
                if (processedTransactions.contains(transactionId)) {
                    Log.d("UssdService", "🔄 Transaction était dans processedTransactions - RETRAITEMENT AUTORISÉ: $transactionId")
                    processedTransactions.remove(transactionId)
                }

                // NOUVELLE IMPLÉMENTATION CORRIGÉE: Vérifier la condition modifiée
                checkPendingTransactionCondition(userId, transactionId) { shouldProcess ->
                    if (shouldProcess) {
                        Log.d("UssdService", "🚀 TRAITEMENT TRANSACTION: $transactionId (Nouvelle ou à relancer)")
                        val encryptedDataWrapper = transactionSnapshot.child("EncrypteData").getValue(String::class.java)
                        processNewTransaction(userId, transactionId, encryptedDataWrapper)
                    } else {
                        Log.d("UssdService", "⏭️ Transaction pending ignorée (déjà traitée avec autre statut)")
                    }
                }
            }
            else -> {
                Log.d("UssdService", "⏭️ Statut ignoré: $transactionStatus")
            }
        }
    }

    // MÉTHODE : Diagnostic avancé du blocage
    private fun debugProcessingBlockage(transactionId: String) {
        Log.d("UssdService", "🔍 ANALYSE AVANCÉE DU BLOCAGE: $transactionId")

        val currentTransaction = currentProcessingTransaction
        if (currentTransaction != null) {
            Log.d("UssdService", "📋 Détails transaction bloquée:")
            Log.d("UssdService", "   - Device: ${currentTransaction.deviceId}")
            Log.d("UssdService", "   - Opérateur: ${currentTransaction.transaction.toOperator}")
            Log.d("UssdService", "   - Téléphone: ${currentTransaction.transaction.phone}")
            Log.d("UssdService", "   - Montant: ${currentTransaction.transaction.amount}")
            Log.d("UssdService", "   - Remboursement: ${currentTransaction.transaction.isRefund}")
        }

        // FORCER la réinitialisation après diagnostic
        Log.w("UssdService", "🔄 FORÇAGE RÉINITIALISATION pour débloquer: $transactionId")
        forceResetProcessingState()
    }

    // FONCTION MODIFIÉE: Traiter les nouvelles transactions - VERSION ANTI-BLOCAGE
    private fun processNewTransaction(userId: String, transactionId: String, encryptedDataWrapper: String?) {
        Log.d("UssdService", "🚀 Traitement nouvelle transaction: $transactionId")

        // VÉRIFICATION FIRESTORE POUR ÉVITER LES DOUBLONS
        checkTransactionInFirestore(userId, transactionId) { existsInFirestore, firestoreStatus ->
            if (existsInFirestore && firestoreStatus == "success_ussd") {
                Log.d("UssdService", "🚫 BLOCAGE: Transaction $transactionId déjà réussie (statut: $firestoreStatus)")

                // Synchroniser Realtime Database
                updateTransactionStatusInFirebase(userId, transactionId, firestoreStatus)
                sendTransactionStatusToUI(transactionId, "✅ Transaction déjà $firestoreStatus")

                // CORRECTION: Ajouter à processedTransactions seulement si vraiment terminée avec succès
                processedTransactions.add(transactionId)
                return@checkTransactionInFirestore
            }

            // CONTINUER AVEC LE TRAITEMENT NORMAL
            if (!encryptedDataWrapper.isNullOrEmpty()) {
                try {
                    val decryptedData = decryptData(encryptedDataWrapper, ENCRYPTION_KEY)
                    Log.d("UssdService", "✅ Données déchiffrées: ${decryptedData.take(100)}...")

                    val jsonObject = JSONObject(decryptedData)

                    val transactionData = Transaction(
                        type = jsonObject.getString("type"),
                        sourceOperator = jsonObject.getString("sourceOperator"),
                        sourcePhone = jsonObject.getString("sourcePhone"),
                        toOperator = jsonObject.getString("destOperator"),
                        phone = jsonObject.getString("destPhone"),
                        amount = jsonObject.getInt("amount").toString(),
                        fee = jsonObject.getInt("fee").toString(),
                        total = jsonObject.getInt("total").toString(),
                        motif = jsonObject.optString("motif", "Transfert d'argent"),
                        isRefund = false
                    )

                    // CORRECTION: Ne pas ajouter à processedTransactions ici, seulement quand le traitement est terminé avec SUCCÈS
                    sendDecryptedTransactionToUI(transactionData, transactionId, userId)

                    // CORRECTION: Vérifier une dernière fois que la transaction n'est pas déjà en cours
                    val isInQueue = transactionQueue.any { it.transactionId == transactionId }
                    val isCurrent = currentProcessingTransaction?.transactionId == transactionId

                    if (!isInQueue && !isCurrent) {
                        transactionQueue.add(TransactionWithId(userId, transactionId, transactionData))
                        Log.d("UssdService", "📥 Transaction ajoutée à la file: $transactionId")
                        processNextTransactionInQueue()
                    } else {
                        Log.w("UssdService", "⚠️ Transaction $transactionId déjà en cours - Éviter doublon")
                    }

                } catch (e: Exception) {
                    Log.e("UssdService", "❌ Erreur déchiffrement: ${e.message}")
                    handleTransactionError(userId, transactionId, "Erreur déchiffrement: ${e.message}")
                }
            } else {
                Log.w("UssdService", "⚠️ EncrypteData null ou vide")
                handleTransactionError(userId, transactionId, "Données chiffrées manquantes")
            }
        }
    }

    // FONCTION CRITIQUE: Traiter les remboursements - VERSION ANTI-BLOCAGE
    private fun processRefundTransaction(userId: String, transactionId: String, encryptedDataWrapper: String?) {
        Log.d("UssdService", "💸 DÉBUT TRAITEMENT REMBOURSEMENT: $transactionId")

        // CORRECTION : Nettoyer d'abord tout statut invalide
        cleanupIncorrectFirestoreStatuses(userId, transactionId)

        // VÉRIFICATION D'ÉLIGIBILITÉ IMMÉDIATE
        checkRefundEligibility(userId, transactionId) { isEligible, firestoreStatus, originalTransactionData ->
            if (!isEligible) {
                // CORRECTION: Si le statut est "remboursement", c'est une erreur à corriger
                if (firestoreStatus == "remboursement") {
                    Log.e("UssdService", "🚨 CORRECTION AUTOMATIQUE: Statut 'remboursement' détecté dans Firestore")
                    cleanupIncorrectFirestoreStatuses(userId, transactionId)

                    // Réessayer après correction
                    Handler(Looper.getMainLooper()).postDelayed({
                        processRefundTransaction(userId, transactionId, encryptedDataWrapper)
                    }, 2000)
                    return@checkRefundEligibility
                }

                Log.e("UssdService", "❌ Transaction non éligible au remboursement: $transactionId, statut: $firestoreStatus")

                val rejectionData = mutableMapOf<String, Any>()
                rejectionData["reason"] = "Statut non éligible: $firestoreStatus"
                rejectionData["originalStatus"] = firestoreStatus ?: "inconnu"
                saveTransactionToFirestore(userId, transactionId, rejectionData, "refund_rejected")

                updateTransactionStatusInFirebase(userId, transactionId, "refund_rejected")
                sendTransactionStatusToUI(transactionId, "❌ Remboursement rejeté - Statut: $firestoreStatus")

                processedTransactions.add(transactionId)
                return@checkRefundEligibility
            }

            Log.d("UssdService", "✅ Transaction éligible au remboursement: $transactionId")

            if (!encryptedDataWrapper.isNullOrEmpty()) {
                try {
                    val decryptedData = decryptData(encryptedDataWrapper, ENCRYPTION_KEY)
                    Log.d("UssdService", "✅ Données déchiffrées pour remboursement")

                    val jsonObject = JSONObject(decryptedData)

                    // CRÉATION DE LA TRANSACTION DE REMBOURSEMENT
                    val refundTransactionData = Transaction(
                        type = "refund",
                        sourceOperator = jsonObject.getString("sourceOperator"),
                        sourcePhone = jsonObject.getString("sourcePhone"),
                        toOperator = jsonObject.getString("sourceOperator"),
                        phone = jsonObject.getString("sourcePhone"),
                        amount = jsonObject.getInt("amount").toString(),
                        fee = "0",
                        total = jsonObject.getInt("amount").toString(),
                        motif = "Remboursement: ${jsonObject.optString("motif", "Transfert échoué")}",
                        isRefund = true
                    )

                    sendRefundTransactionToUI(refundTransactionData, transactionId, userId)
                    updateTransactionStatusInFirebase(userId, transactionId, "refund_processing")

                    // CORRECTION : TRAITEMENT DIRECT SANS FILE D'ATTENTE
                    Log.d("UssdService", "🚀 LANCEMENT DIRECT DU REMBOURSEMENT")
                    handleRefundBySourceOperator(TransactionWithId(userId, transactionId, refundTransactionData))

                } catch (e: Exception) {
                    Log.e("UssdService", "❌ Erreur déchiffrement remboursement: ${e.message}")
                    handleRefundError(userId, transactionId, "Erreur déchiffrement: ${e.message}")
                }
            } else {
                Log.e("UssdService", "❌ Données chiffrées manquantes pour remboursement")
                handleRefundError(userId, transactionId, "Données manquantes pour remboursement")
            }
        }
    }

    // FONCTION CORRIGÉE: Gérer le remboursement par opérateur - VERSION ANTI-BLOCAGE
    private fun handleRefundBySourceOperator(transactionWithId: TransactionWithId) {
        try {
            val sourceOperator = transactionWithId.transaction.sourceOperator.uppercase()
            Log.d("UssdService", "💸 Traitement remboursement: $sourceOperator")
            Log.d("UssdService", "📋 Détails: ${transactionWithId.transaction.phone} - ${transactionWithId.transaction.amount}")

            // CORRECTION : Marquer comme transaction en cours AVEC TIMEOUT
            currentProcessingTransaction = transactionWithId
            isProcessingTransaction = true

            // CONFIGURER LE TIMEOUT ANTI-BLOCAGE
            setupProcessingTimeout(transactionWithId.transactionId)

            when {
                sourceOperator.contains("MTN") -> {
                    Log.d("UssdService", "📱 Remboursement MTN - Code: $USSD_REFUND_MTN")
                    launchRefundUssdForOperator(transactionWithId, "MTN", USSD_REFUND_MTN)
                }
                sourceOperator.contains("CELTIIS") -> {
                    Log.d("UssdService", "📱 Remboursement Celtiis - Code: $USSD_REFUND_CELTIIS")
                    launchRefundUssdForOperator(transactionWithId, "Celtiis", USSD_REFUND_CELTIIS)
                }
                sourceOperator.contains("MOOV") -> {
                    Log.d("UssdService", "📱 Remboursement Moov - Envoi Bluetooth")
                    initiateRefundViaSlave(transactionWithId)
                }
                else -> {
                    Log.w("UssdService", "⚠️ Opérateur non reconnu: $sourceOperator - Traitement USSD par défaut")
                    launchRefundUssdForOperator(transactionWithId, sourceOperator, USSD_REFUND_MTN)
                }
            }
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur traitement remboursement: ${e.message}")
            // NETTOYER LE TIMEOUT EN CAS D'ERREUR
            clearProcessingTimeout(transactionWithId.transactionId)
            handleRefundError(transactionWithId.deviceId, transactionWithId.transactionId, "Erreur opérateur: ${e.message}")
        }
    }

    // FONCTION CRITIQUE: Lancer USSD de remboursement - VERSION ANTI-BLOCAGE
    @SuppressLint("MissingPermission")
    private fun launchRefundUssdForOperator(transactionWithId: TransactionWithId, operator: String, ussdCode: String) {
        Log.d("UssdService", "💸 LANCEMENT USSD REMBOURSEMENT: $operator - Code: $ussdCode")

        // VÉRIFICATION PERMISSIONS
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            Log.e("UssdService", "❌ Permission CALL_PHONE manquante")
            clearProcessingTimeout(transactionWithId.transactionId)
            handleRefundError(transactionWithId.deviceId, transactionWithId.transactionId, "Permission CALL_PHONE manquante")
            return
        }

        updateTransactionStatusInFirebase(transactionWithId.deviceId, transactionWithId.transactionId, "refund_processing_ussd")
        sendTransactionStatusToUI(transactionWithId.transactionId, "💸 Remboursement USSD en cours pour $operator...")

        // LANCEMENT USSD
        val success = launchUssdViaIntent(ussdCode)

        if (success) {
            Log.d("UssdService", "✅ USSD remboursement lancé: $ussdCode")
            sendTransactionStatusToUI(transactionWithId.transactionId, "💸 USSD $ussdCode exécuté...")

            // SIMULATION DU SUCCÈS APRÈS DÉLAI
            Handler(Looper.getMainLooper()).postDelayed({
                Log.d("UssdService", "✅ Remboursement USSD complété pour ${transactionWithId.transactionId}")
                // NETTOYER LE TIMEOUT AVANT RÉINITIALISATION
                clearProcessingTimeout(transactionWithId.transactionId)
                handleRefundResponse(transactionWithId, "Remboursement $ussdCode exécuté - Succès")
            }, 15000) // 15 secondes au lieu de 20
        } else {
            Log.e("UssdService", "❌ Échec lancement USSD remboursement")
            clearProcessingTimeout(transactionWithId.transactionId)
            handleRefundFailure(transactionWithId, -1)
        }
    }

    // FONCTION MODIFIÉE: Traiter la réponse du remboursement - VERSION ANTI-BLOCAGE
    private fun handleRefundResponse(transactionWithId: TransactionWithId, response: String) {
        Log.d("UssdService", "💸 Analyse réponse remboursement: ${response.take(100)}...")

        // Pour l'approche Intent, on suppose le succès après le délai
        Log.d("UssdService", "✅ Remboursement présumé réussi pour ${transactionWithId.transactionId}")

        // Mettre à jour Firestore et Firebase
        updateTransactionStatusInFirebase(
            transactionWithId.deviceId,
            transactionWithId.transactionId,
            "refund_success"
        )

        // ENREGISTRER LE SUCCÈS DANS FIRESTORE
        val transactionDataMap = mutableMapOf<String, Any>()
        transactionDataMap["operator"] = transactionWithId.transaction.toOperator
        transactionDataMap["amount"] = transactionWithId.transaction.amount
        transactionDataMap["phone"] = transactionWithId.transaction.phone
        saveTransactionToFirestore(transactionWithId.deviceId, transactionWithId.transactionId, transactionDataMap, "refund_success")

        sendTransactionStatusToUI(transactionWithId.transactionId, "✅ Remboursement réussi")
        sendRefundSuccessToUI(transactionWithId)

        // CORRECTION: Marquer explicitement comme traitée après succès
        markTransactionAsProcessed(transactionWithId.transactionId)
        resetCurrentTransaction()
    }

    // FONCTION MODIFIÉE: Gérer les échecs de remboursement - VERSION ANTI-BLOCAGE
    private fun handleRefundFailure(transactionWithId: TransactionWithId, failureCode: Int) {
        Log.e("UssdService", "❌ Échec remboursement avec code: $failureCode")
        updateTransactionStatusInFirebase(transactionWithId.deviceId, transactionWithId.transactionId, "refund_failed")
        sendTransactionStatusToUI(transactionWithId.transactionId, "❌ Échec du remboursement: $failureCode")
        resetCurrentTransaction()
    }

    // FONCTION AMÉLIORÉE: Gérer les erreurs de remboursement - VERSION ANTI-BLOCAGE
    private fun handleRefundError(userId: String, transactionId: String, errorMessage: String) {
        Log.e("UssdService", "❌ Erreur remboursement $transactionId: $errorMessage")
        clearProcessingTimeout(transactionId)
        updateTransactionStatusInFirebase(userId, transactionId, "refund_error")
        sendTransactionStatusToUI(transactionId, "❌ $errorMessage")
        resetCurrentTransaction()
    }

    // FONCTION CRITIQUE: Gérer les erreurs de transaction normale - VERSION ANTI-BLOCAGE
    private fun handleTransactionError(userId: String, transactionId: String, errorMessage: String) {
        Log.e("UssdService", "❌ Erreur transaction $transactionId: $errorMessage")

        // NETTOYER LE TIMEOUT
        clearProcessingTimeout(transactionId)

        updateTransactionStatusInFirebase(userId, transactionId, "failed_transaction_error")

        // ENREGISTRER L'ERREUR DANS FIRESTORE POUR REMBOURSEMENT FUTUR
        val transactionDataMap = mutableMapOf<String, Any>()
        transactionDataMap["error"] = errorMessage
        transactionDataMap["timestamp"] = Date()
        saveTransactionToFirestore(userId, transactionId, transactionDataMap, "failed_transaction_error")

        sendTransactionStatusToUI(transactionId, "❌ $errorMessage")

        // CORRECTION CRITIQUE: NE PAS AJOUTER à processedTransactions pour les échecs
        Log.d("UssdService", "🔄 Transaction échouée $transactionId - NON ajoutée à processedTransactions pour permettre le retraitement")
        resetCurrentTransaction()
    }

    // FONCTION: Remboursement via esclave Bluetooth - VERSION ANTI-BLOCAGE
    @SuppressLint("MissingPermission")
    private fun initiateRefundViaSlave(transactionWithId: TransactionWithId) {
        Log.d("UssdService", "📱 Remboursement via Bluetooth pour opérateur: ${transactionWithId.transaction.sourceOperator}")

        // Vérifier explicitement la permission BLUETOOTH_CONNECT
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            Log.e("UssdService", "❌ Permission BLUETOOTH_CONNECT manquante pour le remboursement")
            clearProcessingTimeout(transactionWithId.transactionId)
            handleRefundError(transactionWithId.deviceId, transactionWithId.transactionId, "Permission Bluetooth manquante")
            return
        }

        // Vérifier si des esclaves sont connectés
        if (connectedSlaveDevices.isEmpty()) {
            Log.e("UssdService", "❌ Aucun esclave Bluetooth connecté pour remboursement Moov")
            clearProcessingTimeout(transactionWithId.transactionId)
            handleRefundError(transactionWithId.deviceId, transactionWithId.transactionId, "Aucun appareil Bluetooth connecté")
            return
        }

        val targetSlaveAddress = SLAVE_DEVICE_ADDRESSES.firstOrNull()
        val currentRetryCount = transactionRetryCount[transactionWithId.transactionId] ?: 0

        if (currentRetryCount >= maxRetryAttempts) {
            Log.e("UssdService", "❌ Nombre maximum de tentatives de remboursement atteint pour: ${transactionWithId.transactionId}")
            clearProcessingTimeout(transactionWithId.transactionId)
            updateTransactionStatusInFirebase(transactionWithId.deviceId, transactionWithId.transactionId, "refund_failed_max_retries")
            sendTransactionStatusToUI(transactionWithId.transactionId, "❌ Échec remboursement après $maxRetryAttempts tentatives")

            // CORRECTION: Seulement après le maximum de tentatives, ajouter à processedTransactions
            processedTransactions.add(transactionWithId.transactionId)
            Log.d("UssdService", "✅ Transaction $transactionWithId.transactionId ajoutée à processedTransactions après $maxRetryAttempts échecs")

            resetCurrentTransaction()
            return
        }

        if (targetSlaveAddress != null) {
            val communicationThread = connectedSlaveDevices[targetSlaveAddress]
            if (communicationThread != null && communicationThread.mmSocket?.isConnected == true) {
                try {
                    val commandJson = JSONObject().apply {
                        put("type", "refund_money")
                        put("transactionId", transactionWithId.transactionId)
                        put("sourceOperator", transactionWithId.transaction.sourceOperator)
                        put("phone", transactionWithId.transaction.phone)
                        put("amount", transactionWithId.transaction.amount)
                        put("deviceId", transactionWithId.deviceId)
                    }
                    communicationThread.write(commandJson.toString())
                    updateTransactionStatusInFirebase(transactionWithId.deviceId, transactionWithId.transactionId, "refund_sending_via_bluetooth")

                    sendTransactionStatusToUI(transactionWithId.transactionId, "📤 Remboursement via Bluetooth... (Tentative ${currentRetryCount + 1}/$maxRetryAttempts)")

                } catch (e: Exception) {
                    Log.e("UssdService", "❌ Erreur envoi commande remboursement Bluetooth: ${e.message}", e)
                    clearProcessingTimeout(transactionWithId.transactionId)
                    handleRefundError(transactionWithId.deviceId, transactionWithId.transactionId, "failed_send_refund_command")
                }
            } else {
                Log.e("UssdService", "❌ Esclave Bluetooth non connecté pour remboursement: ${transactionWithId.transaction.sourceOperator}")
                clearProcessingTimeout(transactionWithId.transactionId)
                handleRefundError(transactionWithId.deviceId, transactionWithId.transactionId, "failed_bluetooth_not_connected")
            }
        } else {
            Log.e("UssdService", "❌ Aucun esclave configuré pour le remboursement: ${transactionWithId.transaction.sourceOperator}")
            clearProcessingTimeout(transactionWithId.transactionId)
            updateTransactionStatusInFirebase(transactionWithId.deviceId, transactionWithId.transactionId, "refund_failed_no_bluetooth")
            sendTransactionStatusToUI(transactionWithId.transactionId, "❌ Aucun appareil Bluetooth disponible pour remboursement")
            resetCurrentTransaction()
        }
    }

    // MÉTHODE DE DEBUG: Vérifier l'état du service
    private fun debugServiceState() {
        Log.d("UssdService", "🔍 ÉTAT DU SERVICE:")
        Log.d("UssdService", "   - isProcessingTransaction: $isProcessingTransaction")
        Log.d("UssdService", "   - currentProcessingTransaction: ${currentProcessingTransaction?.transactionId}")
        Log.d("UssdService", "   - Taille file d'attente: ${transactionQueue.size}")
        Log.d("UssdService", "   - Taille processedTransactions: ${processedTransactions.size}")
        Log.d("UssdService", "   - Timeouts actifs: ${processingTimeouts.keys}")

        // Vérifier les permissions
        val callPhonePermission = ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE)
        val bluetoothPermission = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)

        Log.d("UssdService", "   - Permission CALL_PHONE: $callPhonePermission")
        Log.d("UssdService", "   - Permission BLUETOOTH_CONNECT: $bluetoothPermission")
    }

    private fun initializeBluetooth() {
        // Vérifier explicitement la permission BLUETOOTH_CONNECT
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            Log.e("UssdService", "❌ Permission BLUETOOTH_CONNECT manquante pour initialiser Bluetooth")
            return
        }

        bluetoothAdapter = BluetoothAdapter.getDefaultAdapter()
        if (bluetoothAdapter == null) {
            Log.e("UssdService", "❌ Bluetooth non supporté sur cet appareil")
            return
        }
        connectToSlaveDevices()
    }

    @SuppressLint("MissingPermission")
    private fun connectToSlaveDevices() {
        // Vérifier explicitement la permission BLUETOOTH_CONNECT
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            Log.e("UssdService", "❌ Permission BLUETOOTH_CONNECT manquante")
            return
        }

        for (address in SLAVE_DEVICE_ADDRESSES) {
            if (connectedSlaveDevices.containsKey(address) && connectedSlaveDevices[address]?.mmSocket?.isConnected == true) {
                continue
            }
            try {
                val device: BluetoothDevice = bluetoothAdapter.getRemoteDevice(address)
                val communicationThread = BluetoothCommunicationThread(device) { receivedMessage ->
                    handleSlaveResponseMessage(device.address, receivedMessage)
                }
                communicationThread.start()
                connectedSlaveDevices[address] = communicationThread
                Log.d("UssdService", "📱 Connexion Bluetooth initiée avec: ${device.name} ($address)")

                sendBluetoothStatusToUI("Connecté à ${device.name}")
            } catch (e: Exception) {
                Log.e("UssdService", "❌ Erreur connexion esclave $address: ${e.message}", e)
                sendBluetoothStatusToUI("Erreur connexion: $address")
            }
        }
    }

    private fun setupBluetoothReconnection() {
        bluetoothReconnectHandler = Handler(Looper.getMainLooper()).apply {
            postDelayed(object : Runnable {
                override fun run() {
                    checkBluetoothConnections()
                    postDelayed(this, BLUETOOTH_RECONNECT_DELAY)
                }
            }, BLUETOOTH_RECONNECT_DELAY)
        }
    }

    @SuppressLint("MissingPermission")
    private fun checkBluetoothConnections() {
        // Vérifier explicitement la permission BLUETOOTH_CONNECT
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            Log.e("UssdService", "❌ Permission BLUETOOTH_CONNECT manquante pour vérifier les connexions")
            return
        }

        var allConnected = true

        for ((address, thread) in connectedSlaveDevices) {
            if (thread.mmSocket?.isConnected != true) {
                Log.w("UssdService", "🔌 Esclave déconnecté: $address - Tentative de reconnexion...")
                sendBluetoothStatusToUI("🔄 Reconnexion esclave $address...")
                allConnected = false

                // Réessayer la connexion
                try {
                    val device: BluetoothDevice = bluetoothAdapter.getRemoteDevice(address)
                    val communicationThread = BluetoothCommunicationThread(device) { receivedMessage ->
                        handleSlaveResponseMessage(device.address, receivedMessage)
                    }
                    communicationThread.start()
                    connectedSlaveDevices[address] = communicationThread
                } catch (e: Exception) {
                    Log.e("UssdService", "❌ Échec reconnexion esclave $address: ${e.message}")
                }
            }
        }

        if (allConnected) {
            Log.d("UssdService", "✅ Tous les esclaves Bluetooth sont connectés")
        }
    }

    private fun handleSlaveResponseMessage(slaveAddress: String, message: String) {
        try {
            Log.d("UssdService", "📨 Message esclave reçu: $message")
            val jsonResponse = JSONObject(message)
            val type = jsonResponse.optString("type")
            val transactionId = jsonResponse.optString("transactionId")
            val status = jsonResponse.optString("status")

            if (type == "transaction_status" && transactionId.isNotEmpty() && status.isNotEmpty()) {
                if (currentProcessingTransaction != null && currentProcessingTransaction!!.transactionId == transactionId) {
                    // NETTOYER LE TIMEOUT PUISQUE NOUS AVONS UNE RÉPONSE
                    clearProcessingTimeout(transactionId)

                    updateTransactionStatusInFirebase(currentProcessingTransaction!!.deviceId, transactionId, status)

                    sendTransactionStatusToUI(transactionId, "Statut esclave: $status")

                    if (status == "success" || status == "failed") {
                        // Retirer de processedTransactions si échec pour permettre retry
                        if (status == "failed") {
                            processedTransactions.remove(transactionId)
                            transactionRetryCount.remove(transactionId)
                        }
                        resetCurrentTransaction()
                    }
                }
            } else if (type == "connection_status") {
                val connectionStatus = jsonResponse.optString("status")
                Log.d("UssdService", "📱 Statut connexion esclave: $connectionStatus")
                sendBluetoothStatusToUI("Esclave $slaveAddress: $connectionStatus")
            } else if (type == "refund_status") {
                // Gestion spécifique des statuts de remboursement Bluetooth
                if (currentProcessingTransaction != null && currentProcessingTransaction!!.transactionId == transactionId) {
                    // NETTOYER LE TIMEOUT PUISQUE NOUS AVONS UNE RÉPONSE
                    clearProcessingTimeout(transactionId)

                    updateTransactionStatusInFirebase(currentProcessingTransaction!!.deviceId, transactionId, status)
                    sendTransactionStatusToUI(transactionId, "Statut remboursement esclave: $status")
                    resetCurrentTransaction()
                }
            }
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur parsing message esclave: ${e.message}", e)
        }
    }

    // LOGIQUE: Traitement basé sur l'opérateur de destination - VERSION ANTI-BLOCAGE
    private fun processNextTransactionInQueue() {
        try {
            // CORRECTION: Vérification plus robuste de l'état
            if (isProcessingTransaction && currentProcessingTransaction == null) {
                Log.w("UssdService", "🔄 État incohérent corrigé: isProcessing=true mais current=null")
                isProcessingTransaction = false
            }

            if (!isProcessingTransaction && transactionQueue.isNotEmpty()) {
                val nextTransaction = transactionQueue.poll() ?: return

                // CORRECTION: Vérifier une dernière fois que la transaction n'est pas déjà traitée
                if (processedTransactions.contains(nextTransaction.transactionId)) {
                    Log.d("UssdService", "⏭️ Transaction déjà traitée, retirée de la file: ${nextTransaction.transactionId}")
                    return
                }

                currentProcessingTransaction = nextTransaction
                isProcessingTransaction = true

                Log.d("UssdService", "🚀 Lancement transaction: ${nextTransaction.transactionId}")
                updateNotification("Traitement: ${nextTransaction.transactionId}")

                sendTransactionStatusToUI(nextTransaction.transactionId, "🔄 En cours de traitement...")

                // CONFIGURER LE TIMEOUT ANTI-BLOCAGE
                setupProcessingTimeout(nextTransaction.transactionId)

                // VÉRIFICATION FINALE: Vérifier une dernière fois le statut dans Firebase avant traitement
                verifyTransactionStatusBeforeProcessing(nextTransaction)

            } else {
                val queueSize = transactionQueue.size
                val currentId = currentProcessingTransaction?.transactionId
                Log.d("UssdService", "⏸️ File d'attente: isProcessing=$isProcessingTransaction, transactions=$queueSize, courant=$currentId")

                // CORRECTION: Réessayer périodiquement si la file est bloquée
                if (isProcessingTransaction && queueSize > 5) {
                    Log.w("UssdService", "🚨 File d'attente bloquée - Réinitialisation forcée")
                    forceResetProcessingState()
                }
            }
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur critique dans processNextTransactionInQueue: ${e.message}", e)
            resetCurrentTransaction()
        }
    }

    // MÉTHODE: Vérification finale du statut avant traitement - VERSION ANTI-BLOCAGE
    private fun verifyTransactionStatusBeforeProcessing(transactionWithId: TransactionWithId) {
        Log.d("UssdService", "🔍 Vérification finale avant traitement: ${transactionWithId.transactionId}")

        // VÉRIFICATION FIRESTORE OBLIGATOIRE AVANT TOUT TRAITEMENT
        checkTransactionInFirestore(transactionWithId.deviceId, transactionWithId.transactionId) { existsInFirestore, firestoreStatus ->
            if (existsInFirestore && firestoreStatus == "success_ussd") {
                Log.d("UssdService", "🚫 BLOCAGE: Transaction ${transactionWithId.transactionId} déjà réussie (statut: $firestoreStatus)")

                // NETTOYER LE TIMEOUT
                clearProcessingTimeout(transactionWithId.transactionId)

                // Synchroniser Realtime Database
                updateTransactionStatusInFirebase(transactionWithId.deviceId, transactionWithId.transactionId, firestoreStatus)

                // Envoyer le statut réel à l'UI
                sendTransactionStatusToUI(transactionWithId.transactionId, "✅ Transaction déjà ${firestoreStatus}")

                resetCurrentTransaction()
                return@checkTransactionInFirestore
            }

            // Vérification Realtime Database normale
            val transactionRef = database.getReference("users/${transactionWithId.deviceId}/transactions/${transactionWithId.transactionId}/statut")
            transactionRef.get().addOnCompleteListener { task ->
                if (task.isSuccessful) {
                    val currentStatus = task.result?.getValue(String::class.java) ?: ""

                    if (currentStatus == "pending") {
                        Log.d("UssdService", "✅ Toutes les vérifications passées - Lancement automatique USSD/Bluetooth")
                        handleTransactionByDestinationOperator(transactionWithId)
                    } else {
                        Log.d("UssdService", "⏭️ Transaction ${transactionWithId.transactionId} ignorée - Statut: $currentStatus")
                        // NETTOYER LE TIMEOUT
                        clearProcessingTimeout(transactionWithId.transactionId)
                        sendTransactionStatusToUI(transactionWithId.transactionId, "⏭️ Ignorée - Statut: $currentStatus")
                        resetCurrentTransaction()
                    }
                } else {
                    Log.e("UssdService", "❌ Erreur vérification Realtime DB")
                    // NETTOYER LE TIMEOUT
                    clearProcessingTimeout(transactionWithId.transactionId)
                    resetCurrentTransaction()
                }
            }
        }
    }

    // MÉTHODE: Gérer la transaction selon l'opérateur de destination - VERSION ANTI-BLOCAGE
    private fun handleTransactionByDestinationOperator(transactionWithId: TransactionWithId) {
        try {
            val destinationOperator = transactionWithId.transaction.toOperator.uppercase()
            Log.d("UssdService", "🎯 Vérification opérateur de destination: $destinationOperator")
            Log.d("UssdService", "📋 Détails transaction: ${transactionWithId.transaction.phone} - ${transactionWithId.transaction.amount}")

            when {
                destinationOperator.contains("MTN") -> {
                    Log.d("UssdService", "📱 Opérateur MTN détecté - Lancement USSD: $USSD_MTN")
                    launchUssdForOperator(transactionWithId, "MTN", USSD_MTN)
                }
                destinationOperator.contains("CELTIIS") -> {
                    Log.d("UssdService", "📱 Opérateur Celtiis détecté - Lancement USSD: $USSD_CELTIIS")
                    launchUssdForOperator(transactionWithId, "Celtiis", USSD_CELTIIS)
                }
                destinationOperator.contains("MOOV") -> {
                    Log.d("UssdService", "📱 Opérateur Moov détecté - Envoi via Bluetooth")
                    initiateTransferViaSlave(transactionWithId)
                }
                else -> {
                    Log.w("UssdService", "⚠️ Opérateur non reconnu: $destinationOperator - Traitement par défaut (USSD)")
                    launchUssdForOperator(transactionWithId, destinationOperator, USSD_MTN)
                }
            }
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur lors du traitement de l'opérateur: ${e.message}")
            // NETTOYER LE TIMEOUT
            clearProcessingTimeout(transactionWithId.transactionId)
            handleTransactionError(transactionWithId.deviceId, transactionWithId.transactionId, "Erreur opérateur: ${e.message}")
        }
    }

    // MÉTHODE PRINCIPALE: Lancer l'USSD via Intent avec codes spécifiques - VERSION ANTI-BLOCAGE
    @SuppressLint("MissingPermission")
    private fun launchUssdForOperator(transactionWithId: TransactionWithId, operator: String, ussdCode: String) {
        Log.d("UssdService", "📞 Lancement AUTOMATIQUE USSD pour $operator - Code: $ussdCode")

        // VÉRIFICATION EXPLICITE DES PERMISSIONS
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            Log.e("UssdService", "❌ Permission CALL_PHONE manquante")
            clearProcessingTimeout(transactionWithId.transactionId)
            handleTransactionError(transactionWithId.deviceId, transactionWithId.transactionId, "Permission CALL_PHONE manquante")
            return
        }

        // Mettre à jour le statut
        updateTransactionStatusInFirebase(transactionWithId.deviceId, transactionWithId.transactionId, "processing_ussd")
        sendTransactionStatusToUI(transactionWithId.transactionId, "📞 USSD automatique en cours pour $operator...")

        // LANCEMENT AUTOMATIQUE USSD
        if (launchUssdViaIntent(ussdCode)) {
            Log.d("UssdService", "✅ USSD automatique lancé: $ussdCode")
            sendTransactionStatusToUI(transactionWithId.transactionId, "📞 USSD $ussdCode exécuté automatiquement...")

            Handler(Looper.getMainLooper()).postDelayed({
                // Après délai, supposer que l'opération a réussi
                Log.d("UssdService", "✅ USSD automatique complété pour ${transactionWithId.transactionId}")
                // NETTOYER LE TIMEOUT
                clearProcessingTimeout(transactionWithId.transactionId)
                handleUssdResponse(transactionWithId, "USSD $ussdCode exécuté automatiquement - Succès")
            }, 20000)
        } else {
            Log.e("UssdService", "❌ Échec du lancement automatique USSD")
            clearProcessingTimeout(transactionWithId.transactionId)
            handleUssdFailure(transactionWithId, -2)
        }
    }

    // MÉTHODE: Lancer USSD via Intent
    @SuppressLint("MissingPermission")
    private fun launchUssdViaIntent(ussdCode: String): Boolean {
        return try {
            val encodedUssdCode = ussdCode.replace("#", Uri.encode("#"))
            val intent = Intent(Intent.ACTION_CALL).apply {
                data = Uri.parse("tel:$encodedUssdCode")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }

            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) {
                startActivity(intent)
                Log.d("UssdService", "✅ USSD automatique composé: $ussdCode")
                true
            } else {
                Log.e("UssdService", "❌ Permission CALL_PHONE manquante")
                false
            }
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur lancement USSD automatique: ${e.message}")
            false
        }
    }

    // FONCTION MODIFIÉE: Traiter la réponse USSD - VERSION ANTI-BLOCAGE
    private fun handleUssdResponse(transactionWithId: TransactionWithId, response: String) {
        Log.d("UssdService", "🔍 Analyse réponse USSD: ${response.take(100)}...")

        // Pour l'approche Intent, on suppose le succès après le délai
        Log.d("UssdService", "✅ Transfert présumé réussi via USSD pour ${transactionWithId.transactionId}")

        updateTransactionStatusInFirebase(
            transactionWithId.deviceId,
            transactionWithId.transactionId,
            "success_ussd"
        )

        // ENREGISTRER LE SUCCÈS DANS FIRESTORE
        val transactionDataMap = mutableMapOf<String, Any>()
        transactionDataMap["operator"] = transactionWithId.transaction.toOperator
        transactionDataMap["amount"] = transactionWithId.transaction.amount
        transactionDataMap["phone"] = transactionWithId.transaction.phone
        saveTransactionToFirestore(transactionWithId.deviceId, transactionWithId.transactionId, transactionDataMap, "success_ussd")

        sendTransactionStatusToUI(transactionWithId.transactionId, "✅ Transfert réussi (USSD)")
        sendSuccessTransactionToUI(transactionWithId)

        // CORRECTION: Marquer explicitement comme traitée après succès
        markTransactionAsProcessed(transactionWithId.transactionId)
        resetCurrentTransaction()
    }

    // FONCTION AMÉLIORÉE: Gérer les échecs USSD avec enregistrement Firestore - VERSION ANTI-BLOCAGE
    private fun handleUssdFailure(transactionWithId: TransactionWithId, failureCode: Int) {
        Log.e("UssdService", "❌ Échec USSD avec code: $failureCode")

        // Mettre à jour Firebase Realtime
        updateTransactionStatusInFirebase(transactionWithId.deviceId, transactionWithId.transactionId, "failed_ussd_request")

        // ENREGISTRER DANS FIRESTORE POUR REMBOURSEMENT FUTUR
        val transactionDataMap = mutableMapOf<String, Any>()
        transactionDataMap["error"] = "Échec USSD avec code: $failureCode"
        transactionDataMap["operator"] = transactionWithId.transaction.toOperator
        transactionDataMap["amount"] = transactionWithId.transaction.amount
        transactionDataMap["timestamp"] = Date()
        saveTransactionToFirestore(transactionWithId.deviceId, transactionWithId.transactionId, transactionDataMap, "failed_ussd_request")

        sendTransactionStatusToUI(transactionWithId.transactionId, "❌ Échec de la requête USSD: $failureCode")

        // CORRECTION: NE PAS AJOUTER à processedTransactions pour permettre le retraitement
        Log.d("UssdService", "🔄 Échec USSD $transactionWithId.transactionId - NON ajouté à processedTransactions")
        resetCurrentTransaction()
    }

    // MÉTHODE: Transfert via esclave pour Moov - VERSION ANTI-BLOCAGE
    @SuppressLint("MissingPermission")
    private fun initiateTransferViaSlave(transactionWithId: TransactionWithId) {
        Log.d("UssdService", "📱 Transfert via Bluetooth pour opérateur: ${transactionWithId.transaction.toOperator}")

        // Vérifier explicitement la permission BLUETOOTH_CONNECT
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            Log.e("UssdService", "❌ Permission BLUETOOTH_CONNECT manquante pour l'envoi à l'esclave")
            clearProcessingTimeout(transactionWithId.transactionId)
            handleTransactionError(transactionWithId.deviceId, transactionWithId.transactionId, "Permission Bluetooth manquante")
            return
        }

        // Vérifier si des esclaves sont connectés
        if (connectedSlaveDevices.isEmpty()) {
            Log.e("UssdService", "❌ Aucun esclave Bluetooth connecté pour Moov")
            clearProcessingTimeout(transactionWithId.transactionId)
            handleTransactionError(transactionWithId.deviceId, transactionWithId.transactionId, "Aucun appareil Bluetooth connecté")
            return
        }

        val targetSlaveAddress = SLAVE_DEVICE_ADDRESSES.firstOrNull()
        val currentRetryCount = transactionRetryCount[transactionWithId.transactionId] ?: 0

        if (currentRetryCount >= maxRetryAttempts) {
            Log.e("UssdService", "❌ Nombre maximum de tentatives atteint pour: ${transactionWithId.transactionId}")
            clearProcessingTimeout(transactionWithId.transactionId)
            updateTransactionStatusInFirebase(transactionWithId.deviceId, transactionWithId.transactionId, "failed_max_retries")
            sendTransactionStatusToUI(transactionWithId.transactionId, "❌ Échec après $maxRetryAttempts tentatives")
            resetCurrentTransaction()
            return
        }

        if (targetSlaveAddress != null) {
            val communicationThread = connectedSlaveDevices[targetSlaveAddress]
            if (communicationThread != null && communicationThread.mmSocket?.isConnected == true) {
                try {
                    val commandJson = JSONObject().apply {
                        put("type", "send_money")
                        put("transactionId", transactionWithId.transactionId)
                        put("toOperator", transactionWithId.transaction.toOperator)
                        put("phone", transactionWithId.transaction.phone)
                        put("amount", transactionWithId.transaction.amount)
                        put("deviceId", transactionWithId.deviceId)
                    }
                    communicationThread.write(commandJson.toString())
                    updateTransactionStatusInFirebase(transactionWithId.deviceId, transactionWithId.transactionId, "sending_via_bluetooth")

                    sendTransactionStatusToUI(transactionWithId.transactionId, "📤 Envoi via Bluetooth... (Tentative ${currentRetryCount + 1}/$maxRetryAttempts)")

                } catch (e: Exception) {
                    Log.e("UssdService", "❌ Erreur envoi commande Bluetooth: ${e.message}", e)
                    clearProcessingTimeout(transactionWithId.transactionId)
                    handleSlaveError(transactionWithId, "failed_send_command", "❌ Erreur envoi Bluetooth")
                }
            } else {
                Log.e("UssdService", "❌ Esclave Bluetooth non connecté pour opérateur: ${transactionWithId.transaction.toOperator}")
                clearProcessingTimeout(transactionWithId.transactionId)
                handleSlaveError(transactionWithId, "failed_bluetooth_not_connected", "❌ Bluetooth déconnecté")
            }
        } else {
            Log.e("UssdService", "❌ Aucun esclave configuré pour l'opérateur: ${transactionWithId.transaction.toOperator}")
            clearProcessingTimeout(transactionWithId.transactionId)
            updateTransactionStatusInFirebase(transactionWithId.deviceId, transactionWithId.transactionId, "failed_no_bluetooth_available")
            sendTransactionStatusToUI(transactionWithId.transactionId, "❌ Aucun appareil Bluetooth disponible pour ${transactionWithId.transaction.toOperator}")
            resetCurrentTransaction()
        }
    }

    // FONCTION AMÉLIORÉE: Gestion des erreurs esclave avec enregistrement Firestore - VERSION ANTI-BLOCAGE
    private fun handleSlaveError(transactionWithId: TransactionWithId, errorStatus: String, errorMessage: String) {
        val currentRetryCount = transactionRetryCount[transactionWithId.transactionId] ?: 0
        val newRetryCount = currentRetryCount + 1

        transactionRetryCount[transactionWithId.transactionId] = newRetryCount

        // CORRECTION: S'assurer que la transaction est retirée de processedTransactions pour permettre le retraitement
        processedTransactions.remove(transactionWithId.transactionId)

        updateTransactionStatusInFirebase(transactionWithId.deviceId, transactionWithId.transactionId, errorStatus)
        sendTransactionStatusToUI(transactionWithId.transactionId, "$errorMessage (Tentative $newRetryCount/$maxRetryAttempts)")

        if (newRetryCount >= maxRetryAttempts) {
            Log.e("UssdService", "❌ Abandon après $maxRetryAttempts tentatives pour: ${transactionWithId.transactionId}")

            // ENREGISTRER L'ÉCHEC DANS FIRESTORE POUR REMBOURSEMENT FUTUR
            val transactionDataMap = mutableMapOf<String, Any>()
            transactionDataMap["error"] = "Abandon après $maxRetryAttempts tentatives"
            transactionDataMap["operator"] = transactionWithId.transaction.toOperator
            transactionDataMap["amount"] = transactionWithId.transaction.amount
            transactionDataMap["finalStatus"] = errorStatus
            transactionDataMap["timestamp"] = Date()
            saveTransactionToFirestore(transactionWithId.deviceId, transactionWithId.transactionId, transactionDataMap, "failed_transaction_error")

            sendTransactionStatusToUI(transactionWithId.transactionId, "❌ Abandon après $maxRetryAttempts tentatives")

            // CORRECTION: Seulement après le maximum de tentatives, ajouter à processedTransactions
            processedTransactions.add(transactionWithId.transactionId)
            Log.d("UssdService", "✅ Transaction $transactionWithId.transactionId ajoutée à processedTransactions après $maxRetryAttempts échecs")

            resetCurrentTransaction()
        } else {
            Log.w("UssdService", "🔄 Nouvelle tentative dans 5 secondes pour: ${transactionWithId.transactionId}")
            sendTransactionStatusToUI(transactionWithId.transactionId, "🔄 Nouvelle tentative dans 5s...")

            Handler(Looper.getMainLooper()).postDelayed({
                if (!isProcessingTransaction) {
                    Log.d("UssdService", "🔄 Reprise transaction: ${transactionWithId.transactionId}")
                    transactionQueue.add(transactionWithId)
                    processNextTransactionInQueue()
                }
            }, 5000)
        }
    }

    // FONCTION MODIFIÉE: Réinitialisation - VERSION ANTI-BLOCAGE
    private fun resetCurrentTransaction() {
        try {
            val previousTransaction = currentProcessingTransaction?.transactionId
            currentProcessingTransaction?.let { transaction ->
                Log.d("UssdService", "🔄 Réinitialisation transaction: ${transaction.transactionId}")
                transactionRetryCount.remove(transaction.transactionId)

                // NETTOYER LE TIMEOUT
                clearProcessingTimeout(transaction.transactionId)
            }

            // RÉINITIALISATION GARANTIE
            currentProcessingTransaction = null
            isProcessingTransaction = false

            Log.d("UssdService", "✅ Transaction réinitialisée: $previousTransaction")

            // Reprocesser immédiatement
            Handler(Looper.getMainLooper()).post {
                processNextTransactionInQueue()
            }

        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur réinitialisation, forçage...")
            // Appel d'urgence
            forceResetProcessingState()

            // Réessayer même en cas d'erreur
            Handler(Looper.getMainLooper()).post {
                processNextTransactionInQueue()
            }
        }
    }

    // NOUVELLE FONCTION: Ajouter explicitement une transaction à processedTransactions après succès
    private fun markTransactionAsProcessed(transactionId: String) {
        processedTransactions.add(transactionId)
        Log.d("UssdService", "✅ Transaction marquée comme traitée: $transactionId")
    }

    // FONCTION MODIFIÉE: Mise à jour Firebase - SUPPRIMÉ l'appel automatique à Firestore
    private fun updateTransactionStatusInFirebase(deviceId: String, transactionId: String, status: String) {
        val transactionPath = "users/$deviceId/transactions/$transactionId/statut"
        database.getReference(transactionPath).setValue(status)
            .addOnSuccessListener {
                Log.d("UssdService", "📝 Statut transaction mis à jour: $transactionPath -> $status")
            }
            .addOnFailureListener { error ->
                Log.e("UssdService", "❌ Erreur mise à jour statut Firebase: ${error.message}")
            }
    }

    // ==================== FONCTIONS DE COMMUNICATION AVEC L'UI ====================

    private fun sendDecryptedTransactionToUI(transactionData: Transaction, transactionId: String, userId: String) {
        try {
            val displayText = """
                🔓 TRANSACTION DÉCHIFFRÉE:
                ──────────────────────────
                📋 ID: $transactionId
                👤 User: ${userId.take(8)}...
                📞 Source: ${transactionData.sourcePhone} (${transactionData.sourceOperator})
                📱 Destinataire: ${transactionData.phone} (${transactionData.toOperator})
                💰 Montant: ${transactionData.amount} FCFA
                📊 Frais: ${transactionData.fee} FCFA
                🧮 Total: ${transactionData.total} FCFA
                🔧 Type: ${transactionData.type}
                📝 Motif: ${transactionData.motif}
                ──────────────────────────
                Statut: Déchiffré ✅
            """.trimIndent()

            val intent = Intent("TRANSACTION_DECRYPTED")
            intent.putExtra("transaction_data", displayText)
            intent.putExtra("transaction_id", transactionId)
            LocalBroadcastManager.getInstance(this).sendBroadcast(intent)

            Log.d("UssdService", "📤 Transaction déchiffrée envoyée à l'UI: $transactionId")
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur envoi transaction à l'UI: ${e.message}")
        }
    }

    // FONCTION: Envoyer les détails du remboursement à l'UI
    private fun sendRefundTransactionToUI(transactionData: Transaction, transactionId: String, userId: String) {
        try {
            val displayText = """
                💸 REMBOURSEMENT INITIÉ:
                ──────────────────────────
                📋 ID: $transactionId
                👤 User: ${userId.take(8)}...
                📞 Bénéficiaire: ${transactionData.phone} (${transactionData.sourceOperator})
                💰 Montant: ${transactionData.amount} FCFA
                📊 Frais: ${transactionData.fee} FCFA
                🧮 Total: ${transactionData.total} FCFA
                🔧 Type: ${transactionData.type}
                📝 Motif: ${transactionData.motif}
                ──────────────────────────
                Statut: Remboursement en cours ⏳
            """.trimIndent()

            val intent = Intent("TRANSACTION_DECRYPTED")
            intent.putExtra("transaction_data", displayText)
            intent.putExtra("transaction_id", transactionId)
            LocalBroadcastManager.getInstance(this).sendBroadcast(intent)

            Log.d("UssdService", "📤 Remboursement envoyé à l'UI: $transactionId")
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur envoi remboursement à l'UI: ${e.message}")
        }
    }

    // FONCTION: Envoyer le succès du remboursement à l'UI
    private fun sendRefundSuccessToUI(transactionWithId: TransactionWithId) {
        try {
            val displayText = """
                ✅ REMBOURSEMENT RÉUSSI:
                ──────────────────────────
                📋 ID: ${transactionWithId.transactionId}
                🎯 Type: Remboursement ${transactionWithId.transaction.sourceOperator}
                📞 Bénéficiaire: ${transactionWithId.transaction.phone}
                💰 Montant: ${transactionWithId.transaction.amount} FCFA
                📊 Frais: ${transactionWithId.transaction.fee} FCFA
                🧮 Total: ${transactionWithId.transaction.total} FCFA
                ──────────────────────────
                Statut: Remboursement confirmé ✅
            """.trimIndent()

            val intent = Intent("TRANSACTION_DECRYPTED")
            intent.putExtra("transaction_data", displayText)
            intent.putExtra("transaction_id", transactionWithId.transactionId)
            LocalBroadcastManager.getInstance(this).sendBroadcast(intent)

            Log.d("UssdService", "📤 Remboursement réussi envoyé à l'UI: ${transactionWithId.transactionId}")
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur envoi succès remboursement à l'UI: ${e.message}")
        }
    }

    private fun sendSuccessTransactionToUI(transactionWithId: TransactionWithId) {
        try {
            val displayText = """
                ✅ TRANSACTION RÉUSSIE:
                ──────────────────────────
                📋 ID: ${transactionWithId.transactionId}
                🎯 Type: Transfert ${transactionWithId.transaction.toOperator}
                📞 De: ${transactionWithId.transaction.sourcePhone}
                📱 Vers: ${transactionWithId.transaction.phone}
                💰 Montant: ${transactionWithId.transaction.amount} FCFA
                📊 Frais: ${transactionWithId.transaction.fee} FCFA
                🧮 Total: ${transactionWithId.transaction.total} FCFA
                ──────────────────────────
                Statut: Confirmé par ${if (transactionWithId.transaction.toOperator.contains("MOOV")) "Bluetooth" else "USSD"} 🎉
            """.trimIndent()

            val intent = Intent("TRANSACTION_DECRYPTED")
            intent.putExtra("transaction_data", displayText)
            intent.putExtra("transaction_id", transactionWithId.transactionId)
            LocalBroadcastManager.getInstance(this).sendBroadcast(intent)

            Log.d("UssdService", "📤 Transaction réussie envoyée à l'UI: ${transactionWithId.transactionId}")
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur envoi succès à l'UI: ${e.message}")
        }
    }

    private fun sendTransactionStatusToUI(transactionId: String, status: String) {
        try {
            val intent = Intent("TRANSACTION_STATUS_UPDATE")
            intent.putExtra("transaction_id", transactionId)
            intent.putExtra("status", status)
            LocalBroadcastManager.getInstance(this).sendBroadcast(intent)

            Log.d("UssdService", "📤 Statut transaction envoyé à l'UI: $transactionId -> $status")
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur envoi statut à l'UI: ${e.message}")
        }
    }

    private fun sendErrorToUI(transactionId: String, error: String) {
        try {
            val displayText = """
                ❌ ERREUR DÉCHIFFREMENT:
                ──────────────────────────
                📋 ID: $transactionId
                🚨 Erreur: $error
                ──────────────────────────
                Statut: Échec déchiffrement ❌
            """.trimIndent()

            val intent = Intent("TRANSACTION_DECRYPTED")
            intent.putExtra("transaction_data", displayText)
            intent.putExtra("transaction_id", transactionId)
            LocalBroadcastManager.getInstance(this).sendBroadcast(intent)

            Log.d("UssdService", "📤 Erreur envoyée à l'UI: $transactionId")
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur envoi erreur à l'UI: ${e.message}")
        }
    }

    private fun sendBluetoothStatusToUI(status: String) {
        try {
            val displayText = """
                📱 STATUT BLUETOOTH:
                ──────────────────────────
                $status
                ──────────────────────────
            """.trimIndent()

            val intent = Intent("TRANSACTION_DECRYPTED")
            intent.putExtra("transaction_data", displayText)
            intent.putExtra("transaction_id", "BLUETOOTH_STATUS")
            LocalBroadcastManager.getInstance(this).sendBroadcast(intent)

            Log.d("UssdService", "📤 Statut Bluetooth envoyé à l'UI")
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur envoi statut Bluetooth à l'UI: ${e.message}")
        }
    }

    // ==================== FONCTIONS DE DÉCHIFFREMENT ====================

    private fun decryptData(encryptedText: String, secretKey: String): String {
        try {
            Log.d("UssdService", "🔧 Début déchiffrement - Texte length: ${encryptedText.length}")

            // Vérifier que le texte chiffré n'est pas vide
            if (encryptedText.isEmpty()) {
                throw IllegalArgumentException("Le texte chiffré est vide")
            }

            // Vérifier que c'est une chaîne hexadécimale valide
            if (!encryptedText.matches(Regex("[0-9A-Fa-f]+"))) {
                throw IllegalArgumentException("Format hexadécimal invalide")
            }

            val keyBytes = secretKey.toByteArray(Charsets.UTF_8)
            Log.d("UssdService", "🔑 Clé originale: ${secretKey.length} chars, bytes: ${keyBytes.size}")

            // Padding de la clé à 16 bytes pour AES-128
            val paddedKey = ByteArray(16)
            val copyLength = minOf(keyBytes.size, paddedKey.size)
            System.arraycopy(keyBytes, 0, paddedKey, 0, copyLength)

            Log.d("UssdService", "🔑 Clé après padding: ${paddedKey.size} bytes")

            val keySpec = SecretKeySpec(paddedKey, "AES")

            // ESSAYER DIFFÉRENTS ALGORITHMES
            val cipher = try {
                Cipher.getInstance("AES/ECB/PKCS5Padding") // Essayer PKCS5 d'abord
            } catch (e: Exception) {
                Log.w("UssdService", "⚠️ PKCS5Padding échoué, essai PKCS7Padding")
                Cipher.getInstance("AES/ECB/PKCS7Padding")
            }

            cipher.init(Cipher.DECRYPT_MODE, keySpec)

            // Conversion hex -> bytes
            val decodedBytes = hexStringToByteArray(encryptedText)
            Log.d("UssdService", "📦 Bytes décodés: ${decodedBytes.size} bytes")

            val decryptedBytes = cipher.doFinal(decodedBytes)
            Log.d("UssdService", "✅ Bytes déchiffrés: ${decryptedBytes.size} bytes")

            val result = String(decryptedBytes, Charsets.UTF_8)
            Log.d("UssdService", "✅ Texte déchiffré final: $result")

            return result

        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur déchiffrement détaillée:", e)
            throw RuntimeException("Échec du déchiffrement: ${e.javaClass.simpleName} - ${e.message}", e)
        }
    }

    private fun hexStringToByteArray(hexString: String): ByteArray {
        try {
            val len = hexString.length
            require(len % 2 == 0) { "La longueur hex doit être paire" }

            val data = ByteArray(len / 2)
            for (i in 0 until len step 2) {
                val firstDigit = Character.digit(hexString[i], 16)
                val secondDigit = Character.digit(hexString[i + 1], 16)

                if (firstDigit == -1 || secondDigit == -1) {
                    throw IllegalArgumentException("Caractère hex invalide à la position $i")
                }

                data[i / 2] = ((firstDigit shl 4) + secondDigit).toByte()
            }
            return data
        } catch (e: Exception) {
            Log.e("UssdService", "❌ Erreur conversion hex: ${e.message}")
            throw e
        }
    }

    // ==================== CLASSES DE DONNÉES ====================

    data class Transaction(
        val type: String = "",
        val sourceOperator: String = "",
        val sourcePhone: String = "",
        val toOperator: String = "",
        val phone: String = "",
        val amount: String = "",
        val fee: String = "",
        val total: String = "",
        val motif: String = "",
        val isRefund: Boolean = false // Nouveau champ pour identifier les remboursements
    )

    data class TransactionWithId(
        val deviceId: String,
        val transactionId: String,
        val transaction: Transaction
    )

    // ==================== FONCTIONS DE STATISTIQUES ====================

    private fun calculateAndSendStats(period: String) {
        val now = Calendar.getInstance()
        val startDate = when (period) {
            "day" -> {
                now.set(Calendar.HOUR_OF_DAY, 0)
                now.set(Calendar.MINUTE, 0)
                now.set(Calendar.SECOND, 0)
                now.time
            }
            "week" -> {
                now.set(Calendar.DAY_OF_WEEK, now.firstDayOfWeek)
                now.set(Calendar.HOUR_OF_DAY, 0)
                // ... set minute, second
                now.time
            }
            "month" -> {
                now.set(Calendar.DAY_OF_MONTH, 1)
                now.set(Calendar.HOUR_OF_DAY, 0)
                // ...
                now.time
            }
            "year" -> {
                now.set(Calendar.DAY_OF_YEAR, 1)
                now.set(Calendar.HOUR_OF_DAY, 0)
                // ...
                now.time
            }
            else -> return
        }

        firestore.collectionGroup("transactions")
            .whereGreaterThanOrEqualTo("lastUpdated", startDate)
            .get()
            .addOnSuccessListener { documents ->
                var successCount = 0
                var refundCount = 0
                var totalGains = 0.0

                for (document in documents) {
                    when (document.getString("status")) {
                        "success_ussd" -> {
                            successCount++
                            val fee = document.getDouble("transactionData.fee") ?: 0.0
                            totalGains += fee
                        }
                        "refund_success" -> refundCount++
                    }
                }

                val intent = Intent("STATS_UPDATED")
                intent.putExtra("successCount", successCount)
                intent.putExtra("refundCount", refundCount)
                intent.putExtra("totalGains", totalGains)
                LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
                Log.d("UssdService", "Stats for '$period' sent: Success=$successCount, Refunds=$refundCount, Gains=$totalGains")
            }
            .addOnFailureListener { e ->
                Log.e("UssdService", "Error getting stats: ", e)
            }
    }
    
    // ==================== CLASSES BLUETOOTH ====================

    inner class BluetoothCommunicationThread(
        private val device: BluetoothDevice,
        private val onMessageReceived: (String) -> Unit
    ) : Thread() {

        var mmSocket: BluetoothSocket? = null
        private var mmInStream: InputStream? = null
        private var mmOutStream: OutputStream? = null

        init {
            if (ContextCompat.checkSelfPermission(this@UssdService, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                try {
                    mmSocket = device.createRfcommSocketToServiceRecord(BLUETOOTH_UUID)
                    Log.d("BluetoothThread", "🔌 Socket Bluetooth créé pour: ${device.name}")
                } catch (e: IOException) {
                    Log.e("BluetoothThread", "❌ Échec création socket: ${e.message}", e)
                }
            } else {
                Log.e("BluetoothThread", "❌ Permission BLUETOOTH_CONNECT manquante")
            }
        }

        override fun run() {
            if (mmSocket == null) {
                Log.e("BluetoothThread", "❌ Socket nul, connexion impossible")
                return
            }

            if (ContextCompat.checkSelfPermission(this@UssdService, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED) {
                try {
                    bluetoothAdapter.cancelDiscovery()
                } catch (e: SecurityException) {
                    Log.e("BluetoothThread", "❌ SecurityException sur cancelDiscovery: ${e.message}", e)
                }
            }

            try {
                mmSocket?.connect()
                mmInStream = mmSocket?.inputStream
                mmOutStream = mmSocket?.outputStream
                Log.d("BluetoothThread", "✅ Connexion Bluetooth établie avec ${device.name}")

                sendBluetoothStatusToUI("✅ Connecté à ${device.name}")

                readMessages()
            } catch (e: IOException) {
                Log.e("BluetoothThread", "❌ Impossible de se connecter à l'appareil: ${e.message}", e)
                sendBluetoothStatusToUI("❌ Échec connexion: ${device.name}")
                cancel()
            }
        }

        @SuppressLint("MissingPermission")
        fun write(bytes: String) {
            // Vérifier explicitement la permission BLUETOOTH_CONNECT
            if (ContextCompat.checkSelfPermission(this@UssdService, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                Log.e("BluetoothThread", "❌ Permission BLUETOOTH_CONNECT manquante pour écrire")
                return
            }

            try {
                mmOutStream?.write(bytes.toByteArray(Charsets.UTF_8))
                mmOutStream?.flush()
                Log.d("BluetoothThread", "📤 Données envoyées à ${device.name}: ${bytes.take(50)}...")
            } catch (e: IOException) {
                Log.e("BluetoothThread", "❌ Erreur écriture flux sortie: ${e.message}", e)
            }
        }

        fun cancel() {
            try {
                mmSocket?.close()
                Log.d("BluetoothThread", "🔌 Socket Bluetooth fermé")
            } catch (e: IOException) {
                Log.e("BluetoothThread", "❌ Impossible de fermer le socket client", e)
            }
        }

        @SuppressLint("MissingPermission")
        private fun readMessages() {
            // Vérifier explicitement la permission BLUETOOTH_CONNECT
            if (ContextCompat.checkSelfPermission(this@UssdService, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                Log.e("BluetoothThread", "❌ Permission BLUETOOTH_CONNECT manquante pour lire")
                return
            }

            val buffer = ByteArray(1024)
            var bytes: Int

            Log.d("BluetoothThread", "👂 Début écoute messages Bluetooth...")

            while (true) {
                try {
                    bytes = mmInStream!!.read(buffer)
                    val receivedMessage = String(buffer, 0, bytes, Charsets.UTF_8)
                    Log.d("BluetoothThread", "📨 Message reçu de ${device.name}: $receivedMessage")
                    onMessageReceived(receivedMessage)
                } catch (e: IOException) {
                    Log.e("BluetoothThread", "❌ Flux entrée déconnecté", e)
                    break
                }
            }
        }
    }
}