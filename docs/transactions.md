# Transactions

A transaction that failed on chain is returned with status `Failed`, not thrown. For errors, see
[Errors](error-contracts.md).

## First testnet transaction

Transaction examples use Polygon Amoy and can move testnet funds; fund the
wallet from a faucet before sending and switch networks only when you are ready
for production. Mainnet transactions can move real funds.

```kotlin
import technology.polygon.omswallet.utils.parseUnits

val network = Network.AMOY

val txResult = omsWallet.wallet.sendTransaction(
    network = network,
    to = "0x1111111111111111111111111111111111111111",
    value = parseUnits("0.001", 18),
)
```

`sendTransaction` prepares and executes the transaction, then polls the wallet API
status endpoint briefly for an executed status or transaction hash. If the
transaction is still nonterminal when polling times out, the response keeps the
`txnId`, latest status, any available hash, and
`statusResolution = TransactionStatusResolution.TimedOut`. Set
`waitForStatus = false` to return after submission with `NotRequested`;
completed polling returns `Resolved`. Pass
`statusPolling = TransactionStatusPollingOptions(...)` to change `timeoutMs` (default
`60_000`), `intervalMs` (`2_000`), `fastIntervalMs` (`400`), or `fastPollCount` (`5`).
Like `callContract`, the `to`/`value` overload accepts `mode`, which defaults to
`TransactionMode.Relayer`.
Transaction values are raw base-unit integers. Use `parseUnits` to convert
human-entered decimal values before sending. Import the helpers from
`technology.polygon.omswallet.utils`.

## Transaction ID before submitting

Every send and contract call takes an optional `onPrepared`, called with the transaction ID after
the transaction is prepared and before fee selection and the request that submits it. Store the ID
there to check the transaction with `getTransactionStatus` if the call does not return:

```kotlin
val txResult =
    omsWallet.wallet.sendTransaction(
        network = network,
        to = "0x1111111111111111111111111111111111111111",
        value = parseUnits("0.001", 18),
        onPrepared = { txnId -> pendingTransactions.save(txnId) },
    )
```

If it throws, nothing is submitted. `onPrepared` and `selectFeeOption` run on the dispatcher you
called the SDK from.

Cancelling the coroutine cancels the request in flight. It does not reverse a transaction already
submitted, and a send cancelled while it is being submitted may still go through: check its ID
before sending again.

## Full parameters

For raw calldata or transaction parameters beyond `to` and `value`, use the request overload:

```kotlin
val network = Network.AMOY

val txResult = omsWallet.wallet.sendTransaction(
    network = network,
    request = SendTransactionRequest(
        to = "0x3333333333333333333333333333333333333333",
        value = parseUnits("0", 18),
        data = "0x1234",
        mode = TransactionMode.Native,
    ),
)
```

## Address checksums

EVM addresses that receive funds, are called or are granted access are checked before anything is
signed or sent: Ethereum send recipients, contract addresses, `address` values in contract call
arguments (also inside arrays and tuples), and the token, recipient, contract, verifying contract
and `address` parameter constraint values of smart session grants. A mixed-case address whose
EIP-55 checksum does not match fails with `OMSWalletValidationException`. All-lowercase and
all-uppercase addresses carry no checksum and are accepted.

## Calls to the wallet itself

A call by the wallet to its own address can change who controls it, so the SDK refuses it with
`OMSWalletValidationException` before any request: `sendTransaction` with `data` other than `"0x"` (or
`sendTronTransaction` with any non-empty `data`), and a contract call or token transfer whose contract is the
active wallet's address, ignoring case. A plain transfer to the wallet's own address is allowed.

## Call a smart contract

For ABI-style contract calls, use `callContract`. Pass the bare function name as
`method` (for example `"transfer"`, not `"transfer(address,uint256)"`); the wallet
service builds the signature from the `args` types, and the SDK rejects full
signatures with `OMSWalletValidationException` before sending a request:

```kotlin
val txResult = omsWallet.wallet.callContract(
    network = network,
    contractAddress = "0x3333333333333333333333333333333333333333",
    method = "transfer",
    args =
        listOf(
            AbiArg(type = "address", value = JsonPrimitive("0x1111111111111111111111111111111111111111")),
            AbiArg(type = "uint256", value = JsonPrimitive("1000000000000000000")),
        ),
)
```

## Fee options

To pick the first fee option the selected wallet can afford, pass the built-in
selector:

```kotlin
val txResult = omsWallet.wallet.sendTransaction(
    network = network,
    request = SendTransactionRequest(
        to = "0x3333333333333333333333333333333333333333",
        value = parseUnits("0", 18),
        data = "0x1234",
        mode = TransactionMode.Native,
    ),
    selectFeeOption = FeeOptionSelector.firstAvailable,
)
```

For a custom fee picker, return the selected option's `selection`:

```kotlin
val txResult = omsWallet.wallet.sendTransaction(
    network = network,
    request = SendTransactionRequest(
        to = "0x3333333333333333333333333333333333333333",
        value = parseUnits("0", 18),
        data = "0x1234",
        mode = TransactionMode.Native,
    ),
) { feeOptions ->
    if (feeOptions.isEmpty()) {
        // Present the sponsored transaction for confirmation here.
        null
    } else {
        feeOptions.first().selection
    }
}
```

The selector receives `FeeOptionWithBalance` values. For Ethereum fees, `balance`
contains the matching `TokenBalance` when available. For Ethereum, Solana, and Tron
fees, `available` is formatted with the token decimals and is `null` when they are unknown, while
`availableRaw` keeps the raw integer value. `decimals` is exposed as `Int?`, allowing
`FeeOptionSelector.firstAvailable` to select the first affordable option on any
network family. `selection` preserves the quoted option index and the API-provided
`tokenID` when present, falling back to the token symbol. Sponsored
transactions invoke the selector with an empty list; return `null` after acknowledging
the free fee, or throw to stop execution. An exception from the selector or from `onPrepared` reaches
you as the `cause` of an `OMSWalletValidationException`, except cancellation, which passes through.
`FeeOptionSelector.firstAvailable` returns
`null` for that empty list and continues execution as before. An unsponsored transaction
with no selected fee option fails with `OMS_FEE_OPTION_NOT_SELECTED` and nothing is submitted.

## Status

To refresh a transaction later:

```kotlin
val status = omsWallet.wallet.getTransactionStatus(txnId = txResult.txnId)
```

## Solana transfers

For a selected Solana wallet, amounts are smallest units (lamports for SOL and base units for SPL
tokens):

```kotlin
val result =
    omsWallet.wallet.sendSolanaTransfer(
        network = SolanaNetwork.Devnet,
        asset = "SOL",
        to = "solana-recipient-address",
        amount = java.math.BigInteger("1000000"),
    )
```

## Tron transactions

See [Tron wallets](wallets.md#tron-wallets) for wallet creation, address format and supported
networks.

```kotlin
// Replace with the Base58Check (`T…`) address that should receive the funds.
val recipient = "<recipient T… address>"

// TRX transfer. Values are in sun (1 TRX = 1,000,000 sun).
val trxTransfer =
    omsWallet.wallet.sendTronTransaction(
        network = TronNetwork.Nile,
        to = recipient,
        value = java.math.BigInteger("1000000"),
    )

// TRC-20 transfer. The wallet service ABI-encodes the call; address arguments accept `T…`.
val trc20Transfer =
    omsWallet.wallet.callTronContract(
        network = TronNetwork.Nile,
        contractAddress = "TXYZopYRdj2D9XRtbG411XZZ3kM5VkAeBf",
        method = "transfer",
        args =
            listOf(
                AbiArg(type = "address", value = JsonPrimitive(recipient)),
                AbiArg(type = "uint256", value = JsonPrimitive("1000000")),
            ),
    )
```

Omitting `data` from `sendTronTransaction`, or passing an empty string, sends a plain TRX
transfer. Any other value, even `"0x"`, makes the transaction a contract call: `"0x"` calls the recipient
contract's payable fallback.

Pass `maxBurn` (in sun) to `sendTronTransaction` or `callTronContract` to cap the TRX the
transaction may burn. The wallet service quotes the worst case and refuses a cap below it when preparing the
transaction (HTTP 400, upstream `7200` `InvalidRequest`): the call throws
`OMSWalletRequestException` with `OMS_REQUEST_FAILED`, and nothing is sent. The SDK also checks
the quote itself: a quote without `maxBurn`, or with one above the cap, throws
`OMSWalletResponseException` and nothing is sent. A `maxBurn` of zero or less throws
`OMSWalletValidationException` before any request. If prices rise after the quote and the
transaction no longer fits the cap, Execute is refused with `7310` `InvalidFeeOption`
(`OMS_REQUEST_FAILED`) and nothing is broadcast; prepare the transaction again.

Every Tron account gets a daily free bandwidth allowance (600 points, about two TRX
transfers), so prepared Tron transactions are often sponsored even without a relayer.
When the allowance is spent, the wallet service quotes the TRX to burn as a single native fee option,
which a fee selector receives like any other fee option. Tron transactions report
`TransactionStatus.Pending` with a `txnHash` until they solidify (about one minute);
status polling stops once the hash is available.

## Unit formatting

Use `parseUnits` and `formatUnits` from `technology.polygon.omswallet.utils` for raw token amounts.

```kotlin
val rawAmount = parseUnits("1.5", 18)
val displayAmount = formatUnits(rawAmount, 18)
```
