package org.openecard.sc.pcsc

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.nfc.NfcAdapter
import android.nfc.NfcManager
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.awaitCancellation
import org.openecard.sc.iface.ReaderUnavailable
import org.openecard.sc.iface.SharingViolation
import org.openecard.sc.iface.SmartCardStackMissing
import org.openecard.sc.iface.Terminal
import org.openecard.sc.iface.TerminalFactory
import org.openecard.sc.iface.Terminals
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

private val log = KotlinLogging.logger {}

class AndroidTerminalFactory internal constructor(
	val androidActivity: Activity,
) : TerminalFactory {
	override val name: String
		get() = "AndroidNFC"

	companion object {
		fun instance(androidActivity: Activity) = AndroidTerminalFactory(androidActivity)
	}

	private var terminals: AndroidTerminals? = null

	val nfcAdapter: NfcAdapter? by lazy {
		(androidActivity.getSystemService(Context.NFC_SERVICE) as NfcManager).defaultAdapter
	}

	val nfcAvailable: Boolean
		get() = nfcAdapter != null

	val nfcEnabled: Boolean
		get() = nfcAvailable && nfcAdapter?.isEnabled == true

	override fun load() =
		when {
			!nfcAvailable -> {
				throw SmartCardStackMissing("NFC not available on this device.", null)
			}

			!nfcEnabled -> {
				throw ReaderUnavailable("NFC is not enabled in system settings.")
			}

			else -> {
				AndroidTerminals(this, androidActivity, nfcAdapter).also {
					terminals = it
				}
			}
		}

	val tagIntentHandler: ((tag: Intent) -> Unit) = {
		terminals?.androidTerminal?.tagIntentHandler(it)
	}
}

class AndroidTerminals internal constructor(
	override val factory: AndroidTerminalFactory,
	val androidActivity: Activity,
	val nfcAdapter: NfcAdapter?,
) : Terminals {
	val androidTerminal: AndroidTerminal by lazy {
		AndroidTerminal(
			this,
			"AndroidNFCTerminal",
			androidActivity,
			nfcAdapter,
		)
	}

	@OptIn(ExperimentalAtomicApi::class)
	private val entryLock = AtomicBoolean(false)

	@OptIn(ExperimentalAtomicApi::class)
	private val exitLock = AtomicBoolean(false)

	override val supportsControlCommand = false

	override var isEstablished = false

	@OptIn(ExperimentalAtomicApi::class)
	override fun establishContext() {
		val oldValue = entryLock.compareAndExchange(expectedValue = false, newValue = true)
		if (!oldValue) {
			log.debug { "Activating session" }
			androidTerminal.terminalOn()
			isEstablished = true
			exitLock.store(true)
		} else {
			log.warn { "Session already active" }
			throw SharingViolation("Session already active")
		}
	}

	@OptIn(ExperimentalAtomicApi::class)
	override fun releaseContext() {
		val oldValue = exitLock.compareAndExchange(expectedValue = true, newValue = false)
		if (oldValue) {
			log.debug { "Deactivating session" }
			androidTerminal.terminalOff()
			isEstablished = false
			// correct lock value
			entryLock.store(false)
		} else {
			log.warn { "No session to deactivate" }
		}
	}

	override fun list(): List<Terminal> = listOf(androidTerminal)

	override fun getTerminal(name: String): Terminal = androidTerminal

	override suspend fun waitForTerminalChange(currentState: List<String>) {
		if (currentState.union(list().map { it.name }).isNotEmpty()) {
			// requested state differs from actual state
			return
		}
		log.warn { "AndroidTerminals.waitForTerminalChange will never detect a change" }
		awaitCancellation()
	}
}
