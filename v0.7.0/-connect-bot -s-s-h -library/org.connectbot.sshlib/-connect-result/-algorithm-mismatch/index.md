//[ConnectBot SSH Library](../../../../index.md)/[org.connectbot.sshlib](../../index.md)/[ConnectResult](../index.md)/[AlgorithmMismatch](index.md)

# AlgorithmMismatch

[jvm]\
data class [AlgorithmMismatch](index.md)(val message: [String](https://kotlinlang.org/api/core/kotlin-stdlib/kotlin/-string/index.html)) : [ConnectResult](../index.md)

## Constructors

| | |
|---|---|
| [AlgorithmMismatch](-algorithm-mismatch.md) | [jvm]<br>constructor(message: [String](https://kotlinlang.org/api/core/kotlin-stdlib/kotlin/-string/index.html)) |

## Properties

| Name | Summary |
|---|---|
| [message](message.md) | [jvm]<br>val [message](message.md): [String](https://kotlinlang.org/api/core/kotlin-stdlib/kotlin/-string/index.html) |

## Functions

| Name | Summary |
|---|---|
| [legacyOffer](legacy-offer.md) | [jvm]<br>fun [legacyOffer](legacy-offer.md)(): [LegacyOffer](../../-legacy-offer/index.md)?<br>Resolve device-supported legacy options off the UI thread. No connection or policy is changed. |