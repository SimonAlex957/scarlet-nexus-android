package io.github.solberlight.scarletnexus

import android.util.Log
import `in`.dragonbra.javasteam.steam.authentication.AuthSessionDetails
import `in`.dragonbra.javasteam.steam.authentication.IAuthenticator
import `in`.dragonbra.javasteam.steam.authentication.IChallengeUrlChanged
import `in`.dragonbra.javasteam.steam.steamclient.SteamClient
import `in`.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SteamAuthSession {
    interface Listener {
        fun onQr(url: String)
        fun onStatus(message: String)
    }

    data class Result(val accountName: String, val refreshToken: String)

    private val client = SteamClient()
    private val manager = CallbackManager(client)
    @Volatile private var pumping = false
    private var pumpThread: Thread? = null

    fun loginViaQr(listener: Listener): Result {
        val connected = CountDownLatch(1)
        manager.subscribe(ConnectedCallback::class.java) { connected.countDown() }
        startPump()
        try {
            client.connect()
            if (!connected.await(20, TimeUnit.SECONDS)) {
                throw IllegalStateException("Could not connect to Steam.")
            }

            val details = AuthSessionDetails().apply {
                persistentSession = true
                deviceFriendlyName = "Scarlet Nexus Port (Android)"
                authenticator = object : IAuthenticator {
                    override fun getDeviceCode(previousCodeWasIncorrect: Boolean) =
                        CompletableFuture.completedFuture("")
                    override fun getEmailCode(email: String?, previousCodeWasIncorrect: Boolean) =
                        CompletableFuture.completedFuture("")
                    override fun acceptDeviceConfirmation() = CompletableFuture.completedFuture(true)
                }
            }

            val session = client.authentication.beginAuthSessionViaQR(details).get()
            listener.onQr(session.challengeUrl)
            session.challengeUrlChanged = IChallengeUrlChanged { updated ->
                updated?.let { listener.onQr(it.challengeUrl) }
            }
            listener.onStatus("Scan the QR code with Steam Mobile, then approve the sign-in.")
            val poll = session.pollingWaitForResult().get()
            if (poll.accountName.isNullOrBlank() || poll.refreshToken.isNullOrBlank()) {
                throw IllegalStateException("Steam did not return a usable account session.")
            }
            return Result(poll.accountName, poll.refreshToken)
        } finally {
            try {
                client.disconnect()
            } catch (e: Exception) {
                Log.w(TAG, "Steam auth disconnect failed", e)
            }
            stopPump()
        }
    }

    fun abort() {
        try {
            client.disconnect()
        } catch (e: Exception) {
            Log.w(TAG, "Steam auth abort disconnect failed", e)
        }
        stopPump()
    }

    private fun startPump() {
        pumping = true
        pumpThread = Thread {
            while (pumping) manager.runWaitCallbacks(1000)
        }.apply {
            isDaemon = true
            name = "SteamAuthCallbacks"
            start()
        }
    }

    private fun stopPump() {
        pumping = false
        pumpThread?.join(2000)
        pumpThread = null
    }

    companion object {
        private const val TAG = "ScarletNexusSteam"
    }
}
