package org.openecard.sc.pcsc

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.nfc.NfcAdapter
import android.nfc.NfcManager
import android.os.Bundle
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

private val instancePerActivity =
	mutableMapOf<Activity, AndroidTerminalFactory>()

@OptIn(ExperimentalAtomicApi::class)
private val registerDestroyLock = AtomicBoolean(false)
private val DestroyListener =
	object : Application.ActivityLifecycleCallbacks {
		override fun onActivityCreated(
			p0: Activity,
			p1: Bundle?,
		) = Unit

		override fun onActivityDestroyed(p0: Activity) {
			val obsoleteFactory =
				synchronized(instancePerActivity) {
					instancePerActivity.remove(p0)
				}
			log.debug { "Destroying terminal context and factory: $obsoleteFactory for activity: $p0" }
			obsoleteFactory?.terminals?.releaseContext()
		}

		override fun onActivityPaused(p0: Activity) = Unit

		override fun onActivityResumed(p0: Activity) = Unit

		override fun onActivitySaveInstanceState(
			p0: Activity,
			p1: Bundle,
		) = Unit

		override fun onActivityStarted(p0: Activity) = Unit

		override fun onActivityStopped(p0: Activity) = Unit
	}

@OptIn(ExperimentalAtomicApi::class)
private val contextEntryLock = AtomicBoolean(false)

@OptIn(ExperimentalAtomicApi::class)
private val contextExitLock = AtomicBoolean(false)

class AndroidTerminalFactory internal constructor(
	val androidActivity: Activity,
) : TerminalFactory {
	override val name: String
		get() = "AndroidNFC"

	companion object {
		val Activity.terminalFactory
			get() = instance(this)

		@OptIn(ExperimentalAtomicApi::class)
		fun instance(androidActivity: Activity) =
			synchronized(instancePerActivity) {
				// register a cleanuplistener for destroyed activities
				if (registerDestroyLock.compareAndSet(expectedValue = false, newValue = true)) {
					androidActivity.application.registerActivityLifecycleCallbacks(DestroyListener)
				}
				instancePerActivity
					.getOrPut(androidActivity) {
						AndroidTerminalFactory(androidActivity).also {
							log.debug { "Created terminal factory: $it for activity: $androidActivity" }
						}
					}
			}
	}

	internal var terminals: AndroidTerminals? = null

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
				terminals ?: AndroidTerminals(this, androidActivity, nfcAdapter).also {
					terminals = it
				}
			}
		}

	val tagIntentHandler: ((tag: Intent) -> Unit) = {
		terminals?.androidTerminal?.tagIntentHandler(it)
	}
}

private var contextOwner: Any? = null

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
	val contextOwnerReference = Any()

	override val supportsControlCommand = false

	override var isEstablished = false

	@OptIn(ExperimentalAtomicApi::class)
	override fun establishContext() {
		val wasFalse = contextEntryLock.compareAndSet(expectedValue = false, newValue = true)
		if (wasFalse) {
			log.debug { "Activating session" }
			androidTerminal.terminalOn()
			contextOwner = contextOwnerReference
			isEstablished = true
			contextExitLock.store(true)
		} else {
			log.warn { "Session already active" }
			throw SharingViolation("Session already active")
		}
	}

	@OptIn(ExperimentalAtomicApi::class)
	override fun releaseContext() {
		if (contextOwner === contextOwnerReference) {
			val wasTrue = contextExitLock.compareAndSet(expectedValue = true, newValue = false)
			if (wasTrue) {
				log.debug { "Deactivating session" }
				androidTerminal.terminalOff()
				isEstablished = false
				contextEntryLock.store(false)
			} else {
				log.warn { "No session to deactivate" }
			}
		} else {
			log.warn { "Context is owned by other instance" }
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
