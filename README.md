# EVM Client

[![License](https://img.shields.io/github/license/osslabz/evm-client)](LICENSE)
[![Build](https://img.shields.io/github/actions/workflow/status/osslabz/evm-client/build-on-push.yml?branch=dev&label=build&logo=git)](https://github.com/osslabz/evm-client/actions/workflows/build-on-push.yml)
[![Release](https://img.shields.io/github/actions/workflow/status/osslabz/evm-client/release.yml?branch=dev&label=release&logo=semanticrelease)](https://github.com/osslabz/evm-client/actions/workflows/release.yml)
[![Maven Central](https://img.shields.io/maven-central/v/net.osslabz/evm-client?label=Maven%20Central)](https://central.sonatype.com/artifact/net.osslabz/evm-client)

Thin [web3j](https://github.com/web3j/web3j) wrapper that reads ERC-20 token details and balances on EVM chains. It
also reads the latest block number. The API is 0.x and can still change.

## Installation

Requires Java 17 or later.

```xml
<dependency>
    <groupId>net.osslabz</groupId>
    <artifactId>evm-client</artifactId>
    <version>0.1.0</version>
</dependency>
```

### Snapshots

Every push to `dev` publishes the next version as a `-SNAPSHOT` to Central's snapshot repository. Maven doesn't
search that repository by default, so a build that wants a snapshot declares it:

```xml
<repositories>
    <repository>
        <id>central-snapshots</id>
        <url>https://central.sonatype.com/repository/maven-snapshots/</url>
        <releases>
            <enabled>false</enabled>
        </releases>
        <snapshots>
            <enabled>true</enabled>
        </snapshots>
    </repository>
</repositories>
```

## Usage

Connect to Avalanche Mainnet and query information about wrapped AVAX. `EvmClient` is `Closeable`.

```java
try (EvmClient evmClient = new EvmClient(Chain.AVALANCHE_MAIN)) {
    Erc20Token token = evmClient.getTokenInfo("0xb31f66aa3c1e785363f0875a1b74e27b85fd66c7");
    // token.getName() is "Wrapped AVAX", token.getSymbol() is "WAVAX", token.getDecimals() is 18
}
```

## Behavior

- All returned objects are plain DTOs without internal state. They can be serialized, for example to JSON, or passed to
  a cache or session layer.
- All coin, token (ERC-20) and balance objects carry the chain they belong to. This keeps the chain known when one
  application talks to several chains.
- web3j sometimes throws unclassified checked `java.lang.Exception`, and reports an HTTP error status from the node as
  its own `ClientConnectionException`. Both are wrapped in the `RuntimeException`
  `net.osslabz.evmclient.EvmClientException`, so you don't have to handle or declare them.
  `getBalance` and `getLastBlockNumber` also throw it when the node answers with a JSON-RPC error, with the error's
  code and message.

## Logging

The library logs through slf4j-api and ships no binding. The application adds one.

## Development

Tests tagged `live` call a public RPC node and are excluded from the build. Run them with:

```bash
mvn test -Dgroups=live -Dsurefire.excluded.groups=
```

## License

Apache License 2.0, see [LICENSE](LICENSE).
