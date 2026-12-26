package io.horizontalsystems.tronkit.account

import io.horizontalsystems.tronkit.database.Storage
import io.horizontalsystems.tronkit.models.AccountInfo
import io.horizontalsystems.tronkit.models.Address
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap

class AccountInfoManager(
    private val storage: Storage
) {

    // Adapters register their tokens from other threads while a sync reads the set.
    private val watchedTokens = ConcurrentHashMap.newKeySet<Address>()

    var accountActive: Boolean = true
        private set(value) {
            if (value != field) {
                field = value
                _accountActiveFlow.update { value }
            }
        }

    private val _accountActiveFlow = MutableStateFlow(accountActive)
    val accountActiveFlow: StateFlow<Boolean> = _accountActiveFlow

    var trxBalance: BigInteger = storage.getTrxBalance() ?: BigInteger.ZERO
        private set(value) {
            if (value != field) {
                field = value
                _trxBalanceFlow.update { value }
            }
        }

    private val _trxBalanceFlow = MutableStateFlow(trxBalance)
    val trxBalanceFlow: StateFlow<BigInteger> = _trxBalanceFlow

    private val _trc20BalancesMap = ConcurrentHashMap<String, MutableStateFlow<BigInteger>>()

    fun watchTrc20(contractAddress: Address) {
        watchedTokens.add(contractAddress)
    }

    fun trc20AddressesToSync(): List<Address> = watchedTokens.toList()

    fun getTrc20Balance(contractAddress: String): BigInteger {
        return storage.getTrc20Balance(contractAddress) ?: BigInteger.ZERO
    }

    fun getTrc20BalanceFlow(contractAddress: String): StateFlow<BigInteger> = trc20Flow(contractAddress)

    fun handle(accountInfo: AccountInfo) {
        accountActive = true
        storage.saveTrxBalance(accountInfo.balance)
        storage.clearTrc20Balances()
        accountInfo.trc20Balances.forEach { trc20Balance ->
            storage.saveTrc20Balance(trc20Balance.balance, trc20Balance.contractAddress)
            trc20Flow(trc20Balance.contractAddress).value = trc20Balance.balance
        }
        val returnedTokens = accountInfo.trc20Balances.map { it.contractAddress }
        (_trc20BalancesMap - returnedTokens).values.forEach { it.value = BigInteger.ZERO }
        trxBalance = accountInfo.balance
    }

    fun handle(trxBalance: BigInteger) {
        accountActive = true
        storage.saveTrxBalance(trxBalance)
        this.trxBalance = trxBalance
    }

    fun handle(trc20Balance: BigInteger, contractAddress: Address) {
        storage.saveTrc20Balance(trc20Balance, contractAddress.base58)
        trc20Flow(contractAddress.base58).value = trc20Balance
    }

    fun handleInactiveAccount() {
        accountActive = false
        trxBalance = BigInteger.ZERO
    }

    private fun trc20Flow(contractAddress: String): MutableStateFlow<BigInteger> =
        _trc20BalancesMap.getOrPut(contractAddress) { MutableStateFlow(getTrc20Balance(contractAddress)) }
}
