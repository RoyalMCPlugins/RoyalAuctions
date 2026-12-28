## 2026.52.5 - 2026-12-27

### Before you update
- Nothing to do. No settings or database tables change.

### Fixes
- With RoyalItems 2026.52.2 or newer, items in the auction menus show the RoyalItems lines above the price lines, also when RoyalItems doesn't write them on the item.

## 2026.52.4 - 2026-12-27

### Before you update
- Back up `plugins/RoyalAuctions/` and your database, as before any update. This version changes no database tables.
- **If `storage.type` is `MARIADB`:** older versions didn't know that word and kept the auction house in the local file (`auctions.db`). **From this version the server uses the database**, so listings from the file won't be there. To go on with the file, set `storage.type: SQLITE` before you start the new version. If you use the database and later go back to an older version, write `MYSQL` there first, or it uses the file again. The console tells you when a local file is still there. `MYSQL` and `SQLITE` work as before.

### Features
- `MARIADB` works as a storage type and means the same as `MYSQL`.
- The console names categories that have no button in `/ah`, because `gui/browse.yml` has fewer `category-slots` than there are categories.

### Fixes
- An unknown `storage.type` is named in the console. The server then uses SQLite until it is fixed, as before.

## 2026.52.3 - 2026-12-26

### Before you update
- **Back up first.** Copy `plugins/RoyalAuctions/`, with `auctions.db` in it, or your MySQL database. The database is upgraded at the first start, and older versions refuse to open it afterwards. To go back, you need this backup. On MySQL, the database user needs the rights `CREATE`, `ALTER`, `INDEX` and `DROP`.
- Servers that share one MySQL database: stop **all** of them, update them together, then start them. If some of them run without RoyalSkyblock, start those first.
- **With RoyalSkyblock you need version 2026.52.2 or newer.** We recommend updating to 2026.52.4 at the same time. With an older one, or while RoyalSkyblock is missing or not running, the auction house is closed and the console says why.
- **The listing limit now counts per profile.** `listings.max-per-player` and `royalauctions.limit.<n>` used to count all profiles of a player together. Lower them if you want fewer listings.
- **When a profile is deleted, its auctions go with it.** Running listings are cancelled, bidders get their bids back, and items and money waiting in `/ah collect` are deleted.
- Things that already belong to a profile stay there. What a player still has from before there were profiles moves once to their oldest own profile that is not Ironman, when they join.
- On MySQL this starts about five minutes after the update, and those players wait until then. Players with only Ironman profiles get their things once they have another profile.
- If the console says that old data is not moved by itself, staff do it. `/ah admin old-data` lists the players, `/ah admin old-data <player>` moves one.
- On a network, install RoyalSkyblock and RoyalAuctions on the same servers. Without RoyalSkyblock, everything still belongs to the player.
- There are no new settings, and your menu files are not changed.

**If you remove RoyalSkyblock for good:** the auction house stays closed until staff run `/ah admin skyblock-removed confirm` and restart the server. This counts for all Royal plugins on that server. **Only confirm when no server on that database runs RoyalSkyblock any more.** After that, `/ah admin unbind <player> confirm` gives a player what they had on their profiles. It is refused until the removal is confirmed.

### Features
- With RoyalSkyblock, Manage Auctions, View Bids, `/ah collect` and the placeholders show the profile the player is on. A chat line says what they have on their other profiles.
- Messages about a sale, a higher bid or an expired listing name the profile when it is another one.
- `/ah admin unbind` has changed. While RoyalSkyblock runs, use `/ah admin unbind <player> <profile> confirm`. It moves what is left on profiles the player no longer has to the one you name. If the player just left a coop, wait until its members have claimed what was left there.
- Reports to EconGuard name the profiles of both players. This needs EconGuard 2026.52.2.
- For developers: listings, claims and the bid and sold events tell the profile. `AuctionHouse#ownListings` gives a player's listings on their current profile.

### Fixes
- `/ah <player>` and `/ah admin view <player>` also find sellers who have only been on another server with the same database. For other staff commands you get the player's id to use.
- Auctions are handled more safely when profiles change.

### Not tested
- MariaDB. We tested with MySQL 8.4.

## 2026.52.2 - 2026-12-25

### Before you update
- **Back up first.** Copy `plugins/RoyalAuctions/`, with `auctions.db` in it, or your MySQL database. The database is upgraded at the first start, and older versions refuse to open it afterwards.
- Servers that share one MySQL database have to be stopped and updated together.
- **With RoyalSkyblock, auctions now work per profile.** Listings, bids, bought items and money belong to the profile that made them. Everything from before the update stays with the player and can be collected on any profile that may use auctions.
- On a network with RoyalSkyblock, every server that has RoyalSkyblock or RoyalAuctions needs both. Without RoyalSkyblock nothing changes here.
- New settings are added to your `config.yml` with their comments, after a backup. Price hints, bid history and live menus are on by default, also on existing servers.
- `listings.max-per-level` is not added to an existing `config.yml`. Add it by hand if you want it.
- Menu files you already have are not changed. The new `%pay%` placeholder can be added to `gui/bid.yml` and `gui/confirm-bid.yml` by hand.

### Features
- `/ah collect` tells players what waits for them on their other profiles. The listing limit counts all profiles of a player together.
- `/ah admin unbind <player> confirm` lets a player collect the items and money of all their profiles on any profile. Use it when a profile was deleted while something was still waiting on it.
- The highest bidder can raise their own bid and pays only the difference. With RoyalSkyblock, this works on the profile that made the bid.
- Price hints when selling: the lowest Buy It Now price and the last sold price of the same item (`listings.price-hints`). Listings you already have are read once in the background, and hints appear when that is done.
- Open menus update by themselves (`menu-refresh-seconds`, default `1`). With `0` they only update when opened.
- A listing shows its last bids (`bidding.history-lines`, default `5`, `0` to `20`).
- Search filters: `seller:Name`, `min:1m` and `max:5m`, alone or together with a word.
- The number of listings can grow with the player's level from RoyalLevels (`listings.max-per-level`). Off by default.
- New libreforge triggers: `auction_list`, `auction_bid`, `auction_sell` and `auction_buy`. They work for players who are online on that server.
- For developers: events for listed, bid and expired auctions, and filters for rarity and type in the API.
- The console warns when two running servers use the same server id.

### Fixes
- Items and coins stay correct after a crash.
- Messages now say clearly when a player cannot afford a bid or a purchase.
- With `confirmations.bid: false`, a click is not taken as a bid if the minimum rose just before it.
- One server that hangs no longer holds up the other servers on the same MySQL database for long.

### Not tested
- MariaDB. We tested with MySQL 8.4.

## 2026.52.1 - 2026-12-24

### Before you update
- **Back up first.** Copy `plugins/RoyalAuctions/` and your database. The database is upgraded at the first start and older versions refuse to open it afterwards.
- Servers that share one MySQL database have to be stopped and updated together.
- With RoyalSkyblock, sale money and bid refunds are paid while the player is online on a profile that may use auctions. Until then the money waits, and it is paid by itself shortly after they join or change profile. While RoyalSkyblock is installed but not running, the auction house is closed.
- A `config.yml` with a YAML error now stops the plugin at startup. The console names the line.
- New settings are not added to an existing `config.yml`. The log lists the ones that are missing.

### Features
- Optional sale tax, taken from the seller's payout (`listings.tax`). Off by default. Listings keep the tax they were created with.
- Staff tools: `/ah admin view`, `remove`, `remove-all`, `ban`, `unban` and `bans`.
- Collect everything at once with `/ah collect all` or a button in the collection menu. If you already have a `gui/collection.yml`, copy the `collect-all` button into it.
- Placeholders per player for listings, bids, outbid auctions, items to collect and earnings.
- RoyalSkyblock can keep gamemodes such as Ironman out of listing, bidding, buying and collecting.
- An event other plugins can cancel before a player lists, bids, buys or collects.

### Fixes
- Items and payments are saved with the RoyalSkyblock profile, so both stay correct after a crash.
- Auctions sort by their current bid.
- One listing that can't be settled no longer holds up the others.

## 2026.52.0 - 2026-12-23

### Features
- match categories by the namespace of an item's item_model (#68) (`d359245`)

### Other
- Strip tool attribution footers from PRs and comments (#66) (`518c920`)

## 2026.50.4 - 2026-12-11

### Features
- let RoyalMayors perks change the listing fee (`ae4c7be`)

### Fixes
- clamp a fee multiplier passed in from outside (`90b3c80`)

## 2026.50.3 - 2026-12-10

### Features
- report sales to EconGuard with the item sold (`32d0e7b`)

### Fixes
- an unreadable sold item never holds up a sale's report (`5c1db8e`)

## 2026.50.2 - 2026-12-10

### Features
- let another plugin draw the menus through AuctionHouse and AuctionMenus (`dba18de`)

### Fixes
- log which Vault economy is in use (`116c186`)
- open the chest menu when another plugin's menus fail, and refuse a sale without a real slot and item (`f3f8630`)
- load after EcoBits and RoyalEconomy (#61) (`227184a`)
- read k/m/b/t shorthand amounts exactly (`7388871`)
- show an exact fee, one message on instant delivery, and note settings an old config.yml lacks (`a84e1d7`)

### Other
- Block RoyalJoin hotbar items from listings (#56) (`699936c`)

## 2026.50.1 - 2026-12-09

### Fixes
- check command aliases again after late command registration (`58492a3`)
- warn when a later plugin takes a command alias (`38022a9`)
- store the item_name of a listed item so search finds it (`6ee1143`)

## 2026.50.0 - 2026-12-09

### Features
- register extra command labels from command-aliases (`e1a2fd5`)
- list the held item at a fixed price with /ah sell <price> (`0c26bb5`)
- fire AuctionSoldEvent when a sale is committed (`fa516e3`)
- price listings in currencies other plugins register (`4d4fb05`)
- let several servers share one MySQL auction database (`d330561`)

### Fixes
- release the quick-sale guard when a service call throws (`5d3e84b`)
- one /ah sell <price> at a time per seller (`997dcb7`)
- refuse extra /ah sell arguments and report replaced aliases (`98c75ba`)
- fall back to the stored item name whenever the item cannot be read (`38b4169`)
- keep a bid's notices and report when the listed item no longer reads (`cb6cf9e`)
- keep the stored name when a sold item no longer reads, and decode it only for the receipt (`4af5643`)
- name the sold item in the player's language when earnings are collected (`a708b3e`)
- read the listed item's name before the fee is taken (`9f5b7da`)
- show item names in the player's language in chat messages (`cf4df86`)
- announce a console-resolved sale only when that call finished it (`7194416`)
- fire AuctionSoldEvent when a purchase is resolved from the console (`5c8ac71`)
- retry the cross-server notice poll after a failed delivery (`a8b5a57`)
- keep a browse page loading when one listing's item can't be categorised (`8320252`)
- categorise stale listings on the main thread and store them in one batch (`cb58063`)
- keep the legacy payment retry list in memory instead of re-reading the folder every pass (`562b8e9`)
- prune finished operations and long-gone servers, and index event age (`7ba9ff5`)
- upsert the recovery heartbeat and skip the notice lookup when no event was added (`2921218`)
- acknowledge and finish an exchange in one commit (`6a082bb`)
- count the hub's bids and listings in one query instead of loading them (`b62c4cc`)
- keep held sale payouts out of the recovery scan and index earnings by player (`4fa263c`)
- run one browse fetch at a time per menu and size the database threads to the pool (`2c48045`)
- index price and category browsing and reuse the match count between pages (`4fa7c35`)
- keep the prune lease across its daily run and stop on a failed index (`e007054`)

### Refactors
- let the payment journal wait for an effect that answers later (`2daa3e5`)

### Documentation
- document /ah sell <price> and command-aliases (`8ef4f78`)
- a failed player-data save is acknowledged, not held (`e61f6a3`)
- say each server needs its own database for now (`680371d`)

## 2026.41.2 - 2026-10-11

### Fixes
- cancel a queued dialog answer when the prompt is dismissed (`2e5b758`)

## 2026.41.1 - 2026-10-11

### Fixes
- re-check the player is still the same session after async work (`3e7d07e`)

## 2026.41.0 - 2026-10-10

### Features
- remind players on join of items and earnings waiting in /ah collect (`2be8ae4`)
- search listings by translated item name and by enchantment (`39fdc2a`)
- optional manual collection of sale earnings (`b6c4de0`)

### Fixes
- stop the Back button hiding Search in the browse menu (`dfb9b3e`)
- honour EconGuard's trade veto on bids and purchases (`0c6fd1c`)
- make the custom bid prompt translatable (`2846939`)
- read menu text and exchange reasons from messages.yml (`ca9d0b2`)

### Refactors
- read all player-facing text from config (`6c9f5b6`)
- align the text dialog with the shared TextInput (`a0a32dc`)
- replace the sign input with a native text dialog (`6c742cd`)

### Documentation
- add AGENTS.md with the suite's development standards (`a057019`)

### Other
- Close open menus on disable (`9ebaa15`)

## 2026.40.0 — 2026-10-03

### 🐛 Fixes
- use the ISO week-year for release versions (`7cc2336`)

## 2026.39.1 — 2026-09-24

### 🐛 Fixes
- finish in-flight exchanges on shutdown and honour listing-limit permissions (`f112121`)
- literal message placeholders, atomic category reloads, stricter config checks (`ca46e09`)
- guard sign prompts, stale menus and repeat clicks (`b204bb3`)
- scope MySQL migrations, index browse filters, harden duplicate checks (`c2b35bc`)
- keep the sign prompt off block entities and blocks already in use (`6e85386`)

### 📝 Documentation
- add MIT license (`7c642fa`)

## 2026.39.0 — 2026-09-23

### 🔧 Other
- paper-api 26.2.build.121-stable -> 26.2.build.123-stable (`c606b57`)

## 2026.37.0 — 2026-09-13

### 🐛 Fixes
- identify recovery workers in server startup logs (`10af515`)
- journal auction exchanges and recover interrupted settlement (`0130b7b`)
- retain unresolved payment settlements and prevent unsafe retries (`91a95a2`)
- release at 10:00 Central or later, not exactly 10:00 (`639cfec`)

## 2026.36.0 — 2026-09-06

### ✨ Features
- bounded retention for the audit tail (`b8b3ffa`)
- while-you-were-away summary on join (`81d238b`)
- anti-snipe bid extension (`fe3fd49`)
- ENDING_SOON browse sort (`fc77ff9`)
- optional sellable-categories restriction on listings (`89d8903`)

### 🐛 Fixes
- close the last-second-bid race in the expiry sweep (`b773288`)

### 📝 Documentation
- state the Paper 26.2-or-newer requirement (`271097f`)

## 2026.32.0 — 2026-08-07

### ✨ Features
- report anonymous usage stats via bStats (`e5d15cd`)

### 🐛 Fixes
- actually play menu sounds (`fe3d8d4`)
- return escrowed create-flow items on shutdown instead of destroying them (`05b7532`)

### ⚡ Performance
- page auction browsing in SQL instead of in memory (`859bc62`)

## 2026.29.1 — 2026-07-17

### 🐛 Fixes
- don't swallow a failed migration as 'column already exists' (`e2996cd`)
- pass the Modrinth payload as a file, not inline (`f4b007a`)

## 2026.29.0 — 2026-07-17

### ✨ Features
- player-head icons + eco-style direct row/column (`56fc719`)
- add ConfigValidator for load-time sanity checks (`fbb2d21`)
- report auction money movements to EconGuard (`797e9b8`)

