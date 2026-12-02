package io.galva.sdk.impl.transaction

import io.galva.common.logger.Logger
import io.galva.identity.Identity
import io.galva.network.request.transactions.ObserveTransactionsRequest
import io.galva.network.request.transactions.ObservedTransaction
import io.galva.network.service.ServiceResult
import io.galva.network.service.TransactionService
import io.galva.sdk.impl.billing.PlayPurchases
import io.galva.sdk.impl.billing.PlayTransaction
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Reports the device's newest Play purchase of each product to `POST /v1/transactions/observe`, so Galva can join
 * store notifications for it to the current user, including purchases made by the app's own paywall
 * or another billing SDK. The counterpart of iOS's `StoreKitTransactionObserver`.
 *
 * - Reports after every purchase update Galva's billing client sees ([onPurchasesUpdated]), after a
 *   purchase in an in-app message completes through any billing layer ([onTransactionCompleted]),
 *   and from the account's current purchases ([sweep]) on every app entry and on
 *   `Galva.reconcileTransactions()`.
 * - For each product id, only the newest purchase in the PURCHASED state is sent, so several
 *   active subscriptions are all reported in one request; pending purchases are skipped.
 * - Each purchase is reported once per process. [reset] (on logout) lets the new anonymous user report
 *   it again; a report that fails is retried on the next app entry.
 * - Nothing is read or sent while the user is opted out.
 */
internal class TransactionObserver(
    private val service: TransactionService,
    private val identity: () -> Identity?,
    private val isOptedOut: () -> Boolean,
    private val logger: Logger,
) {
    private val mutex = Mutex()

    /** `orderId|purchaseToken` of the purchases reported in this process; guarded by [mutex]. */
    private val reported = mutableSetOf<String>()

    suspend fun onPurchasesUpdated(purchases: List<PlayTransaction>) = report(purchases, "purchase update")

    /** A purchase from an in-app message, whichever billing client ran it (e.g. RevenueCat's). */
    suspend fun onTransactionCompleted(transaction: PlayTransaction) = report(listOf(transaction), "message purchase")

    /** On app entry: re-reads the account's purchases from Play. */
    suspend fun sweep(source: PlayPurchases) {
        if (isOptedOut()) {
            logger.debug { "transactions observe skipped (opted out)" }
            return
        }
        report(source.query(), "app entry")
    }

    suspend fun reset() = mutex.withLock { reported.clear() }

    private suspend fun report(purchases: List<PlayTransaction>, trigger: String) = mutex.withLock {
        if (isOptedOut()) {
            logger.debug { "transactions observe skipped (opted out)" }
            return@withLock
        }
        val latest = latestPurchasedPerProduct(purchases)
        if (latest.isEmpty()) {
            logger.debug { "transactions observe: no purchased transaction ($trigger)" }
            return@withLock
        }
        val pending = latest.filter { it.key !in reported }
        if (pending.isEmpty()) {
            logger.debug { "transactions observe: ${latest.joinToString { it.orderId.toString() }} already reported ($trigger)" }
            return@withLock
        }
        val user = identity()?.takeUnless { it.isEmpty() } ?: return@withLock
        val request = ObserveTransactionsRequest(
            anonymousId = user.anonymousId,
            endUserId = user.userId,
            transactions = pending.map { ObservedTransaction(it.orderId, it.purchaseToken) },
        )
        when (val result = service.observeTransactions(request)) {
            is ServiceResult.Success -> {
                pending.forEach { reported += it.key }
                logger.info {
                    "Transactions observed: ${pending.joinToString { it.orderId ?: "no order id" }} ($trigger)"
                }
            }
            is ServiceResult.Error ->
                logger.info { "transactions observe skipped (offline?); retried on the next app entry" }
            is ServiceResult.Failure ->
                logger.warn { "transactions observe rejected with HTTP ${result.status}; retried on the next app entry" }
            is ServiceResult.UnknownError ->
                logger.warn(result.exception) { "transactions observe failed; retried on the next app entry" }
        }
    }

    internal companion object {
        private val PlayTransaction.key get() = "$orderId|$purchaseToken"

        /**
         * The newest purchase in the PURCHASED state for each product id, oldest first, each
         * purchase once. A multi-product purchase competes under every product it lists; a
         * purchase without product ids stands on its own.
         */
        fun latestPurchasedPerProduct(purchases: List<PlayTransaction>): List<PlayTransaction> =
            purchases
                .filter { it.purchased }
                .flatMap { purchase ->
                    purchase.productIds.ifEmpty { listOf("token:${purchase.purchaseToken}") }.map { it to purchase }
                }
                .groupBy({ it.first }, { it.second })
                .values
                .map { group -> group.maxBy { it.purchaseTime } }
                .distinctBy { it.purchaseToken }
                .sortedBy { it.purchaseTime }
    }
}
