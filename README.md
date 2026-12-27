# RoyalAuctions

An auction house for Paper servers, where players sell items to each other at a fixed price or to the highest bidder. It works on its own, and keeps the data of custom items from the eco plugins.

- Buy It Now listings and auctions with bids, a listing fee and an optional sale tax
- Categories, search by name, enchantment, seller or price, and a rarity filter with EcoItems
- Every menu is a file you can change
- SQLite for one server, or MySQL and MariaDB to share one auction house between servers
- Works per profile with RoyalSkyblock

## Requirements

Paper 26.2 or newer on Java 25, Vault, and an economy plugin that works through Vault. Everything else is optional.

## Documentation

- Setup, commands, menus and settings: https://royalmcplugins.github.io/plugins/royalauctions/
- Events, currencies and the API: https://royalmcplugins.github.io/plugins/royalauctions/developers

### Several servers, one auction house

See [Storage and several servers](https://royalmcplugins.github.io/plugins/royalauctions/storage#one-auction-house-across-servers).

### Currencies

See [Other currencies](https://royalmcplugins.github.io/plugins/royalauctions/listings#other-currencies), and [Adding a currency](https://royalmcplugins.github.io/plugins/royalauctions/developers#adding-a-currency) for developers.

### Recovery

See [If something goes wrong](https://royalmcplugins.github.io/plugins/royalauctions/troubleshooting#recovery), and the detailed [recovery guide](docs/RECOVERY.md) in this repository.

## Download

[GitHub releases](https://github.com/RoyalMCPlugins/RoyalAuctions/releases)

## Building

With Maven and JDK 25. This also runs the tests and writes `target/RoyalAuctions.jar`:

```bash
mvn package
```

## License

MIT, see [LICENSE](LICENSE).
