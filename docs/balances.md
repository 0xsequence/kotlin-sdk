# Balances and networks

## Token balances

```kotlin
val walletAddress = requireNotNull(omsWallet.wallet.activeWallet).address

val tokenBalances = omsWallet.indexer.getBalances(
    walletAddress = walletAddress,
    networks = listOf(Network.POLYGON, Network.BASE, Network.ARBITRUM),
    contractAddresses = listOf("0x3333333333333333333333333333333333333333"),
    includeMetadata = true,
)

tokenBalances.nativeBalances.forEach { balance ->
    println("${balance.symbol} ${balance.balance}")
}

tokenBalances.balances.forEach { balance ->
    println("${balance.contractInfo?.symbol.orEmpty()} ${balance.contractInfo?.decimals ?: 0}")
}
```

Query native SOL and fungible token balances through the Solana indexer gateway:

```kotlin
val result =
    omsWallet.indexer.getSolanaBalances(
        walletAddress = "solana-wallet-address",
        networks = listOf(SolanaNetwork.Mainnet, SolanaNetwork.Devnet),
    )
result.balances.forEach(::println)
```

`getBalances` returns a `BalancesResult`. `includeMetadata` defaults to `true`, so
`balance.contractInfo` and `balance.tokenMetadata` carry token contract details and
NFT/token metadata; pass `includeMetadata = false` to omit them.

The call succeeds when some networks fail to answer. `errors` lists them as
`IndexerNetworkError(chainId, reason)`; their balances are missing from the result, not zero.
`errors` is empty when all networks answered. `getTransactionHistory` reports failed networks the
same way, and their transactions are missing.

`getBalances` and `getTransactionHistory` accept a `TokenBalancesPageRequest` with `page` and
`pageSize`, plus the indexer's optional cursor fields `column`, `before`, `after`, and `sort`
(`SortBy` with `SortOrder.DESC` or `SortOrder.ASC`). Omitted fields are not sent. The returned
`page` (`TokenBalancesPage`) carries the same fields when the indexer returns them.

## Transaction history

```kotlin
val history = omsWallet.indexer.getTransactionHistory(
    walletAddress = walletAddress,
    networks = listOf(Network.POLYGON, Network.BASE, Network.ARBITRUM),
)
```

## Tron balances

Use `getTronBalances` for TRX and TRC-20 balances. Omit `networks` to query both Tron
Mainnet and Nile, or pass either network explicitly. Results have the same structure as
`getSolanaBalances`: precision-safe raw and formatted balance strings, with TRC-20
entries (`TronBalance.FungibleToken`) identified by `tokenStandard` and `contractAddress`
where Solana tokens use `tokenProgram` and `mintAddress`. Pass
`contractAddresses` or `excludedContractAddresses` to filter tokens. Individual network
failures are reported in `errors` without discarding balances returned by the other
requested network.

Here `wallet` is a [Tron wallet](wallets.md#tron-wallets).

```kotlin
val balances =
    omsWallet.indexer.getTronBalances(
        walletAddress = wallet.address,
        networks = listOf(TronNetwork.Nile),
    )
balances.balances.forEach { balance ->
    println("${balance.network} ${balance.symbol} ${balance.formattedBalance}")
}
```
