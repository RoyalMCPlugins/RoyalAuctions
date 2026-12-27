# RoyalAuctions

A Hypixel-style Auction House for Paper, built to work properly with the **eco suite**
(EcoItems, EcoArmor, Talismans, Reforges, EcoPets, EcoScrolls, StatTrackers) — and to work
just as well on a server that has none of them.

Part of a suite with [RoyalBank](https://github.com/RoyalMCPlugins/RoyalBank),
[RoyalBazaar](https://github.com/RoyalMCPlugins/RoyalBazaar) and
[EconGuard](https://github.com/RoyalMCPlugins/EconGuard).

---

## Contents

- [Requirements](#requirements)
- [Install](#install)
- [Commands](#commands)
- [Permissions](#permissions)
- [Menus](#menus)
- [Searching](#searching)
- [Bidding](#bidding)
- [Price hints](#price-hints)
- [Categories](#categories)
- [Item tiers](#item-tiers)
- [Confirmations](#confirmations)
- [Sale tax](#sale-tax)
- [RoyalSkyblock profiles and Ironman](#royalskyblock-profiles-and-ironman)
- [Mayor fee discounts](#mayor-fee-discounts)
- [Currencies](#currencies)
- [Storage](#storage)
- [Reliability and recovery](#reliability-and-recovery)
- [PlaceholderAPI](#placeholderapi)
- [NPCs (Citizens)](#npcs-citizens)
- [Quests and battle passes (libreforge)](#quests-and-battle-passes-libreforge)
- [Building](#building)
- [Gotchas](#gotchas)

---

## Requirements

| | |
|---|---|
| **Server** | Paper 26.2 or newer (Java 25) |
| **Required** | Vault **and an economy provider** (EssentialsX, CMI, an EcoBits currency with `vault: true`, …) |
| **Optional** | eco suite, PlaceholderAPI, EconGuard, Citizens, RoyalMayors, RoyalLevels |

The eco suite is entirely optional. Without it you lose custom-item categorisation and the tier
filter; everything else works, and the plugin never touches an eco class.

## Install

1. Drop `RoyalAuctions.jar` into `plugins/`.
2. Start the server. Configs generate on first run.
3. `/ah` — done.

JDBC drivers and HikariCP are downloaded at runtime by Paper's library loader; nothing is shaded.

---

## Commands

Base command `/auctionhouse`, aliases **`/ah`**, `/auctions`, `/auction`.
Add more names (a translated one, for example) with `command-aliases` in `config.yml`; they keep the
command's tab completion and apply on restart.

| Command | What it does |
|---|---|
| `/ah` | Open the **hub** — Auction Browser, View Bids, Manage Auctions |
| `/ah browse` | Straight to the browser |
| `/ah bids` | Auctions you have bid on ("top bidder on X of Y") |
| `/ah sell` *(or `create`)* | Create-auction flow |
| `/ah sell <price>` | List the held stack at a fixed price in money, for the default duration, without the menu |
| `/ah search <query>` | Search listings by name or enchantment, also with `seller:Name`, `min:1m` and `max:5m` |
| `/ah listings` | Manage your own listings |
| `/ah collect` | Claim purchases and returned items |
| `/ah <username>` | View that player's active auctions, also when they have only been on another server that shares the database |
| `/ah category` | **Admin.** Inspect the held item: category, *which rule matched*, and tier |
| `/ah reload` | **Admin.** Reload config, categories, menus, rarities |
| `/ah recovery [page]` | **Admin.** Inspect pending exchanges and held operations |

## Permissions

| Node | Default | |
|---|---|---|
| `royalauctions.use` | `true` | Open and browse |
| `royalauctions.sell` | `true` | List items (checked on every way into the create menu, not only `/ah sell`) |
| `royalauctions.limit.<n>` | — | Allow up to `<n>` active listings, overriding `max-per-player` (per profile with RoyalSkyblock); the highest granted wins, also over a lower `max-per-level` |
| `royalauctions.limit.unlimited` | — | No active-listing cap |
| `royalauctions.admin` | `op` | `/ah reload`, `/ah category`, `/ah recovery`; no listing cap |

> NPCs run commands **as the clicking player**, so they inherit that player's permissions. If you
> restrict `royalauctions.use`, a player without it clicking the NPC gets nothing — that's expected.

---

## Menus

Every screen is a file in `gui/`, authored in the **EcoMenus dialect** — the same shape you already
know from EcoMenus/EcoShop.

```yaml
title: "&8Auction Browser"
rows: 6

mask:
  items:
    - red_stained_glass_pane      # 1
    - black_stained_glass_pane    # 2
  pattern:
    - "A10000000"                 # digits = mask.items filler
    - "A20000000"                 # 0 / letters = named dynamic regions
    - "A67777777"

regions:
  category-slots: "A"             # column 1: the category buttons
  content-slots: "0"              # the listing grid

slots:
  - id: sort
    item: 'hopper name:"&eSort: &f%sort%"'
    lore:
      - "&7Click to change sorting."
    location:                     # 1-based row/column, not raw slot indexes
      row: 6
      column: 6
    left-click:
      - id: ah_sort
```

Files: `hub`, `browse`, `bids`, `seller`, `manage`, `collection`, `create`, `duration`,
`bid`, `confirm-purchase`, `confirm-auction`, `confirm-bid`, `confirm-cancel`.

**Two extensions over stock EcoMenus:**

- **Named mask regions** — one menu can have several dynamic areas (`content-slots` *and*
  `category-slots`), not just one.
- **Per-click actions** — `left-click:` and `right-click:` can do *different* things. A button with
  no `right-click:` behaves the same on both, so nothing changes for buttons that don't care.

**List placeholders.** A lore line that is *exactly* `%tier_list%` (or `%type_list%`) expands into
**one line per option**, with the current one marked — that's how the filter buttons show their
whole list rather than just the current value:

```yaml
  - id: tier
    item: 'nether_star hide_attributes name:"&eItem Tier"'
    lore:
      - "&7Filter listings by item tier."
      - ""
      - "%tier_list%"             # -> "> EPIC" for current, dimmed for the rest
      - ""
      - "&eLeft-click &7to go up"
      - "&eRight-click &7to go down"
    left-click:
      - id: ah_tier_prev
    right-click:
      - id: ah_tier_next          # swap these two to reverse the direction
```

**Effect ids:** `ah_hub` `ah_browse` `ah_bids` `ah_manage` `ah_collection` `ah_create` `ah_search`
`ah_sort` `ah_tier_prev` `ah_tier_next` `ah_type_prev` `ah_type_next` `ah_clear_filters`
`ah_prev_page` `ah_next_page` `ah_set_price` `ah_set_duration` `ah_toggle_type` `ah_remove_item`
`ah_continue` `ah_confirm` `ah_confirm_purchase` `ah_confirm_bid` `ah_confirm_cancel` `ah_bid_min`
`ah_bid_custom` `ah_back` `ah_cancel` `close_inventory`

> ⚠️ **YAML gotcha:** an inline item spec containing a **colon followed by a space** must be quoted,
> or SnakeYAML reads it as a mapping and the file fails to load:
> ```yaml
> item: 'hopper name:"&eSort: &f%sort%"'    # quoted — correct
> item: hopper name:"&eSort: &f%sort%"      # BREAKS the file
> ```

---

## Searching

A search matches a listing when its name contains the text, or when the item carries an enchantment
the text names. Add a level to match only that level, as a number or a Roman numeral up to X:
`sharpness`, `sharp`, `silk touch`, `sharpness 5`, `sharpness V`, `minecraft:sharpness`. Applied
enchantments and enchanted books both count; lore does not. Enchantment names of 3 letters or more
match partially (`prot` finds every protection enchantment); shorter text only matches an exact id.

**Seller and price.** Add `seller:Name`, `min:1m` or `max:5m` to a search, in any order, with or without
other text: `diamond seller:Alex max:5m`. The seller is the exact name, ignoring case. The price is the one
the browser shows, so an auction counts with its current bid; `k`, `m`, `b` and `t` work as they do for prices.
The prices are in each listing's own currency.

**Other languages.** The server only knows English names, so a search for what a French player sees
(`casque`, `tranchant`) finds nothing by default. Copy Minecraft language files into
`plugins/RoyalAuctions/lang/` and run `/ah reload`. For `fr_fr.json`: in a client's
`.minecraft/assets/indexes/<version>.json`, look up `minecraft/lang/fr_fr.json` and copy the file
under `assets/objects/` that its hash names. Searches then also match unnamed vanilla items and
enchantments by their name in any loaded language, ignoring case and accents. Items renamed by the
seller are matched on that name, as before.

**Upgrading.** Enchantments are stored with each listing when it is created, in the `enchantments`
column of `ra_listings` (added automatically). Listings created before this version are indexed once,
in the background, about five seconds after startup; until that finishes, some of them may not show up
in enchantment searches.

---

## Bidding

A bid is paid at once and refunded when someone outbids it. A player who already leads and bids again only
pays the difference; if the auction is lost or taken down later they get the whole bid back. If someone else
outbid them in the meantime, the raise is refused instead of charging the whole bid.

The bid screen and Manage Auctions list an auction's last bids (`bidding.history-lines`, 5 by default, 0 for
none).

With `confirmations.bid: false`, a click on the minimum bid in the second after it went up is not taken, so
nobody pays a price they hadn't seen yet.

Open menus stay up to date: the time left, the current bid and whether a listing is still up are refreshed
every `menu-refresh-seconds` (1 by default, 0 to refresh only when a menu is opened). All open menus share one
database read per refresh. In lists, the time counts down in steps of five seconds until the last five minutes.
Listings never move to another slot while a menu is open.

In a custom `gui/bid.yml` or `gui/confirm-bid.yml`, `%pay%` is what the bid costs the player now.

---

## Price hints

The create, confirm and Buy It Now screens show its cheapest Buy It Now listing and its last sale in the same
currency. Turn them off with `listings.price-hints: false`.

Listings compare when their items are the same in everything but stack size and wear: enchantments, name, lore,
variant and data stored by other plugins. An item with its own unique data (a kill counter, for example) has
nothing to compare with. Prices are worked out per item and shown for the
size of the stack at hand. A filled shulker box or bundle has no price. The last sale goes back as far as
`closed-retention-days` keeps closed listings.

**Upgrading.** Existing listings are indexed once in the background, about five seconds after startup.
Until that finishes, no prices are shown.

---

## Categories

One file per category in `categories/`. **The file name is the category id**, so
`categories/weapons.yml` defines `weapons`. Add a category by dropping in a file; remove it by
deleting the file. Column 1 of the browser is ordered by each file's `priority` (lowest first).

```yaml
# categories/weapons.yml
display-name: "&cWeapons"
icon: DIAMOND_SWORD
priority: 10

match:
  items:                                  # exact pins - see below
    - "ecoitems:brazen_sword"
    - "minecraft:trident"
  eco-namespaces: ["ecoarmor"]            # a whole eco plugin -> one category
  item-model-namespaces: ["myserver"]     # items whose item_model is myserver:*
  material-suffixes: ["_SWORD", "_AXE"]
  materials: ["BOW", "CROSSBOW"]
  material-prefixes: []
  tags: ["WEAPON"]                        # EDIBLE BLOCK ARMOR TOOL WEAPON
  any: false                              # the catch-all
```

**Exactly one category must be the catch-all** (`any: true`, highest `priority` number) or items
matching nothing would have nowhere to go. That's `tools_misc.yml` by default.

### How an item's category is decided

Most rules **infer** a category from the item's **base material** — which is only ever a *guess* for
a custom item. A custom dagger built on a `STICK` would land in Misc. So:

1. **`match.items:`** — an exact pin. Accepts eco ids *and* vanilla (`minecraft:trident`).
   **Beats every other rule, in any category, at any priority.** This is the escape hatch.
2. `match.eco-namespaces:` — a whole eco plugin maps to one category. `match.item-model-namespaces:` does
   the same for items whose `item_model` component is in that namespace (`myserver:ruby`), whatever
   plugin or data pack made them.
3. `materials` / suffixes / prefixes / `tags` — inference from the base material.
4. `any: true` — the catch-all.

### Two tools so none of this is a black box

- **`/ah category`** (holding an item) prints the item key, where it lands, **which rule decided
  it**, and its tier.
- **A startup audit** logs every eco item that only hit the catch-all:

  ```
  [RoyalAuctions] Category audit: 24 of 141 eco item(s) fell through to 'tools_misc'.
                  Pin them under a category's match.items: if they belong elsewhere:
                    - ecoitems:enchanted_diamond
                    - stattrackers:arrows_shot
                    ...
  ```

  This tells you **exactly** which items are worth pinning, instead of leaving you to enumerate
  every material in the game. When everything resolves it prints
  `Category audit: all 124 eco items resolved to a category.`

### Zero-inference mode

```yaml
category-options:
  strict-items: true    # ONLY items pinned via match.items: get a category.
                        # Everything else goes to the catch-all. No guessing at all.
```

### Renaming a category

Category is stamped on a listing when it's created, so renaming one would strand every existing
listing under an id no button matches. RoyalAuctions **re-derives and persists** those on load
instead:

```
[RoyalAuctions] Re-categorised 3 listing(s) whose category no longer exists.
```

Migrating from an older version with an inline `categories:` block in `config.yml`? It's split into
`categories/*.yml` automatically on first start, and the plugin tells you the old block can be
deleted.

---

## Item tiers

**Tiers are eco's rarities.** They're read straight from `plugins/EcoItems/rarities/`.

The important part — and it isn't obvious — is that **EcoItems' `rarities/` folder is the rarity
registry for the *whole* eco suite, not just EcoItems.** Each rarity file has an `items:` list that
can claim items from **any** eco namespace:

```yaml
# plugins/EcoItems/rarities/rare.yml
lore:
  - "&9&lRARE"
weight: 3
items:
  - ecoitems:enchanted_diamond
  - talismans:starter_talisman
  - reforges:stone_sharp
  - ecoarmor:set_miner_helmet
  - ecopets:frog_spawn_egg
  - ecoscrolls:scroll_hot_potato_book
```

So there is **no per-plugin mapping config**, and RoyalAuctions never compiles against a paid
plugin. Whatever rarity an item shows in-game is exactly what the tier filter sorts by — one source
of truth, no drift. Add a rarity file, and it becomes filterable.

An item's rarity comes from either a rarity's `items:` list **or** an EcoItems item's own `rarity:`
field. If several rarities claim an item, the **highest `weight` wins** (that's why `none` ships with
weight 100).

Tiers are discovered automatically. `config.yml` only *curates* the filter:

```yaml
tiers:
  enabled: true
  order:                  # cycle order; discovered rarities not listed are appended
    - common
    - uncommon
    - rare
    - epic
    - legendary
    - mythic
  hide: []                # rarities to leave out of the filter entirely
  icons:
    epic: PURPLE_DYE
```

The tier is resolved **once, when the listing is created**, and stored on the row — browsing never
recomputes it. Listings created before this version have no tier and appear only under *No Filter*.

Without EcoItems installed, the tier filter simply reports `0 tiers` and sits inert.

---

## Confirmations

Buy-It-Now and Create always had a confirm screen. Bids and cancellations did **not** — and both
move real value on a single click (a bid takes the money immediately and holds it until you're
outbid or the auction ends). Both are now gated, including the *typed* bid amount, which is exactly
where you'd fat-finger an extra zero.

```yaml
confirmations:
  bid: true
  cancel: true
  purchase: true
```

Set one to `false` and the code falls **straight through** to the action — no screen is rendered, so
you pay nothing for the feature.

---

## Collecting sale earnings manually

With `listings.manual-earnings-collection: true`, money from a sale is not deposited when the item
sells. It waits, journaled like any other payout, until the seller clicks **Earnings** in the
Collection menu, so it only reaches their balance on purpose (useful with bounty plugins). Bid
refunds are still paid at once, and turning the option off pays out whatever is waiting.

Existing installs keep their `gui/collection.yml`; copy the `earnings` slot from the bundled file to
get the button (effect `ah_claim_earnings`, placeholder `%earnings%`). The same goes for `collect-all`
(effect `ah_claim_all`), which takes every item there is room for.

## Sale tax

Off by default. `listings.tax.percent` (and an optional `minimum`) is taken from the seller's payout when
a listing sells: from the price of a buy-now purchase, or the winning bid of an auction. The buyer pays
the listed price either way, and the tax leaves the economy.

```yaml
listings:
  tax:
    percent: 0.01     # 1% of the final price
    minimum: 0.0
```

- A listing keeps the tax it was created with, so turning the tax on, changing it or a new mayor never
  touches listings already up.
- The confirm screen shows the tax, and for a buy-now listing what the seller will receive. In a custom
  `gui/confirm-auction.yml`, `%tax%` is the rate.
- EconGuard gets the full price as the seller's income and the tax as its own `sale-tax` payment.
- `%royalauctions_tax_percent%` is the configured rate.

## RoyalSkyblock profiles and Ironman

With a RoyalSkyblock that has `blocked-features` (newer than 2026.52.0), a gamemode that lists `auctions`
is kept out of every action, not only out of the `/ah` command. `auctions.sell`, `auctions.bid`,
`auctions.buy` and `auctions.collect` block one part.

The auction house works per profile:

- A listing, a bid and a purchase belong to the profile the player is on when they make it. The bought or
  returned item, the sale money and a bid refund go to that profile, and can only be collected there.
- `/ah collect`, Manage Auctions and View Bids show what belongs to this profile, and tell the player in chat what they
  have on their other profiles.
- `max-per-player` counts per profile. A player can't buy or bid on their own listings from another profile.
- A leader who raises their bid pays only the difference on the profile that leads. From another profile
  they pay the whole bid, and the first one is refunded to its profile.
- When a coop member leaves and RoyalSkyblock pays them out, their auctions move to the profile that is paid. If
  the coop keeps their things instead, they go to the member who claims them.
- When a profile is deleted, everything on it goes with it: its running auctions are cancelled and the bidders get their
  bids back, and the items and money that waited in `/ah collect` are gone. An auction it was leading carries on: the
  seller still gets the bid when it ends, and nobody gets the item.

Without RoyalSkyblock there is nothing to set up: everything belongs to the player.

Adding RoyalSkyblock to a server that already had auctions:

- RoyalSkyblock 2026.52.2 or newer is needed. With an older one the auction house stays closed and the console says why.
- What a player has from before moves once, by itself, to their oldest own profile that is not Ironman. Until they have
  one, it stays stored. `/ah admin old-data` lists who still has something from before.
- On MySQL this starts five minutes after the update, and those players wait that long for the auction house. If a server
  without RoyalSkyblock used the same database in the last 30 days, or this one ran without it for a while, nothing
  moves by itself: use `/ah admin old-data <player>`.
- On a network, install RoyalSkyblock and RoyalAuctions on the same servers. One without RoyalSkyblock only shows what
  belongs to no profile, and one without RoyalAuctions misses a coop member being paid out there.

Removing RoyalSkyblock again:

- After a start without it the auction house stays closed, so nobody loses or gets anything by accident. Put
  RoyalSkyblock back, or type `/ah admin skyblock-removed confirm` and restart if it is gone for good. That counts for
  every Royal plugin on the server.
- What was on profiles stays stored. `/ah admin unbind <player> confirm` gives a player everything they had on theirs.

Payments and profile changes:

- Sale money and bid refunds are only paid while the player is online on their profile, because a payment
  to someone offline would land on whichever profile they were last on. It arrives a few seconds after they
  join or change profile, or within a minute.
  On another profile they are told of a sale or of being outbid at once, with the name of the profile it is for.
- A player can't change profile while a bid, purchase, listing or claim of theirs is still going through.
- Taking an item out of an inventory, or putting one in, counts as done once RoyalSkyblock has saved the
  profile, so a crash can't copy or lose it. If the save fails, the item is moved back.
- After a payment RoyalSkyblock is asked to save as well, for economies that keep balances in the profile.
- While RoyalSkyblock is installed but not running, nobody can use the auction house and payouts wait.

## More listings by level

With RoyalLevels installed, `listings.max-per-level` in `config.yml` lets players with a higher level have more
listings. The highest level they have reached replaces `max-per-player`:

```yaml
listings:
  max-per-player: 7
  max-per-level:
    10: 9
    25: 12
```

A player who also has `royalauctions.limit.<n>` gets the larger of the two, and `-1` means unlimited. No levels are
set by default, and an existing `config.yml` doesn't get the setting by itself. Listings above the limit, for example
after changing to a RoyalSkyblock profile with a lower level, stay up; only new ones are refused. For a few seconds
after joining, until their level has loaded, a player has the normal limit. `%royalauctions_max_listings%` shows the
player's limit.

## Mayor fee discounts

With RoyalMayors installed, a mayor perk can change a seller's listing fee. The percent part and
`listings.fee.minimum` are both multiplied, so a halved fee also halves the minimum. The multiplier is
kept within `listings.fee.mayor-multiplier-min` (default `0.25`) and `mayor-multiplier-max` (default
`1.0`), and a fee that isn't zero never drops below 0.01 (or 1 in a currency without decimals). The
confirm screen shows the discounted fee and confirming charges exactly that. Without RoyalMayors,
fees are unchanged.

A perk on `auction_tax` changes the [sale tax](#sale-tax) the same way, within
`listings.tax.mayor-multiplier-min` and `-max`; the perk in force when the item is listed counts.

## Currencies

Listings are priced in Vault money by default. Other plugins can add currencies: each listing keeps
the currency it was created in, and its bids, fee, payouts and outbid refunds all use it.

```yaml
currencies:
  money:
    enabled: true
  tokens:             # registered by another plugin
    enabled: true     # off until enabled here
```

- The create screen has a **Currency** button cycling through the enabled currencies that are
  registered. Its label is `currencies.<id>` in `messages.yml` (the id when missing). Prices with
  more decimals than the currency allows are refused.
- `listings.min-price`, `listings.max-price`, `listings.fee` and `bidding.min-increment` apply to
  every currency, in the listing's currency; fees and bid increments are rounded up to its decimals.
  Money follows the Vault economy's `fractionalDigits()`; an economy that does not round (-1) keeps
  every digit.
- While a listing's currency is not registered, buying and bidding on it are refused and payouts in
  it wait; they are never paid in another currency.
- Sorting by price keeps each currency's listings together: currencies by id, then price within each.
- Unclaimed earnings, the collection button and join reminders show one total per currency.
- EconGuard reports and its trade veto only cover money. With an EconGuard that values items
  (2026.50.4 or newer) each money sale is reported with its item, so a listing sold far below or far
  above the item's worth is checked for the difference instead of the full price.
- With RoyalSkyblock the reports name the profiles of both players, if the EconGuard is new enough to store them.
- Existing installs keep their `gui/` files: copy the `currency` slot from the bundled `create.yml`
  (effect `ah_toggle_currency`). In `browse.yml`, `%price_formatted%` and `%starting_price_formatted%`
  are in the listing's currency, while `%price%` stays a bare number. In `messages.yml`,
  `gui.bid-price-line` and `gui.bin-price-line` now get the formatted amount: remove a unit written
  after `{price}`.

### Adding a currency

Implement `com.mystipixel.royalauctions.api.AuctionCurrency` and register it with Bukkit's
`ServicesManager` (`softdepend: [RoyalAuctions]`). RoyalAuctions follows registrations and
unregistrations as they happen. `scale()` (digits after the decimal point) must be 0 to 6 and stay
the same for an id; see its Javadoc for amounts recorded before a change.

```java
getServer().getServicesManager().register(AuctionCurrency.class, new TokenCurrency(), this, ServicePriority.Normal);
```

`withdraw` and `deposit` are called on the main thread and may complete on any thread. Each call
carries the journal operation ID. After applying it successfully, return true for repeats without
moving value again. A deposit returning false may be retried with the same ID. `false` means
nothing moved (a refused withdrawal, a deposit to retry later); completing exceptionally means the
outcome is unknown, and the exchange is held for `/ah recovery`. Shutdown waits up to ten seconds
for answers still pending.

### Sale events

`com.mystipixel.royalauctions.api.AuctionSoldEvent` fires on the main thread once a sale is
committed, in any currency: a buy-now purchase, or an auction that ended with a bid. It carries the
listing ID, seller, buyer, price (before the sale tax), currency ID, item name and whether it was an
auction. It cannot be cancelled. A purchase whose acknowledgement a crash interrupted is reported
when recovery finishes it, so key anything you record on the listing ID.

### Listing, bid and expiry events

`AuctionListedEvent`, `AuctionBidEvent` and `AuctionExpiredEvent`, in the same package, fire on the main
thread of the server where it happened: once a listing is up, once a bid is paid and leads, and once a
listing ends without a buyer. They can't be cancelled either, and like a sale they are reported when recovery
finishes an interrupted exchange; one that finishes while the server is stopping is not reported. Each carries the listing, and so does `AuctionSoldEvent.listing()`.

### Refusing an action

`com.mystipixel.royalauctions.api.AuctionPreActionEvent` fires on the main thread before a player lists,
bids, buys or collects, however they got there (command, menu, another plugin's menu). Nothing has moved
yet. Cancel it to refuse, and tell the player why: RoyalAuctions stays silent. Listing fires it more than
once, so don't count listings with it.

### Drawing your own menus

A plugin that draws the auction house in its own interface (a custom GUI, a client-side screen)
registers `com.mystipixel.royalauctions.api.AuctionMenus` with Bukkit's `ServicesManager`.
RoyalAuctions asks it each time a command or a link opens a menu, and opens its own chest menu when
the answer is `false` or none is registered.

```java
getServer().getServicesManager().register(AuctionMenus.class, new MyMenus(), this, ServicePriority.Normal);
```

Build those menus with `com.mystipixel.royalauctions.api.AuctionHouse`, which RoyalAuctions
registers once enabled: settings, listings, bids, collection and earnings, and the actions (buy, bid,
withdraw, claim, sell) with the same checks, payments, journal and messages as the chest menus. Call
it on the main thread; its callbacks run on the main thread. `browse(Filter, …)` filters by category, rarity,
auctions or Buy It Now and a search as players type it; `rarities()`, `bids(…)` and `prices(…)` give the rarity
filter, an auction's bid history and what an item goes for.

## Updating

New settings are added to `config.yml` at startup after an update, with their comments. Your own lines are not changed,
and the file from before is kept next to it as `config.yml.bak-<date>`.

## Storage

```yaml
storage:
  type: SQLITE            # or MYSQL
  refresh-seconds: 5      # MYSQL: how often notices from other servers are checked
  server-id: ""           # empty: generated and kept in server-id.txt
  sqlite-file: auctions.db
  mysql:
    host: localhost
    port: 3306
    database: royalauctions
    username: root
    password: ""
    properties: "useSSL=false&characterEncoding=utf8&allowPublicKeyRetrieval=true"
    pool-size: 10
```

HikariCP over JDBC. Listings, collection items, bids and notifications are stored alongside a
persistent operation journal, resource reservations, and operator reconciliation history.
MySQL requires InnoDB tables; SQLite uses WAL with full synchronous commits. The schema version is
kept in `ra_schema_version` and the job leases in `ra_lease`.

### Several servers, one auction house

Point every server at the same MySQL/MariaDB database and they share one auction house: a hub and
island servers all see the same listings, bids and collections.

- **Every exchange reserves the listing in the database first.** A bid, purchase, cancel or expiry
  takes a lock row for the listing before any money moves, so two servers can't sell the same item
  or accept two bids against the same price. A deadlock between servers is retried.
- **Notices follow the player.** When an item sells or a bid is beaten on one server, the seller or
  bidder gets the notice on whichever server they're on, within `refresh-seconds`. The "new bid on
  your item" line still only reaches a seller on the server where the bid was placed.
- **One server runs the expiry sweep and the daily prune.** They run on whichever server holds the
  lease (`ra_lease`). If the sweep's server stops, another takes over within two sweep intervals;
  set `expiry-sweep-seconds` the same on every server, because the holder's interval is the one that
  counts. The prune moves to another server a day after its server stops.
- **Servers that start together take turns migrating the schema** (`ra_schema_version`). From this
  version on, an older RoyalAuctions refuses to start against a database a newer one has migrated.
- **The economy must be shared too.** Payments and refunds move Vault money on the server that
  processes them, which may not be the one the player is on. If each server has its own balances,
  money ends up on the wrong server; use a network-wide economy such as RoyalBank.
- **Keep the `categories/` files the same on every server.** A server that doesn't know a listing's
  category files it again by its own rules, and two servers with different rules keep refiling.
- **Stop every server before updating, and update them all together.** An older build that keeps running on
  the shared database doesn't know what a newer one stores, such as a bid's profile, and can leave items or
  money where their owner can't collect them.
- **A notice can rarely show twice** if a player switches servers at the moment it is delivered. It
  is never lost.
- **Each server needs its own `server-id`.** Left empty, it is made up and kept in `server-id.txt`; don't copy
  that file to another server. Two running servers with the same id are reported in the log.
- **Keep the servers' clocks in sync** (NTP). Listing end times are written with the clock of the
  server that created or extended them.

Items are stored with Paper's `serializeAsBytes()`, which preserves the **full** NBT/component data
— so eco custom items survive a listing intact with no per-plugin code, and even survive the eco
plugin being uninstalled.

> **`ra_bids` is new.** The listing row only ever stored the *current* top bidder, so once you were
> outbid there was no record you had ever bid — which made "auctions I've bid on" unknowable. Every
> bid is now recorded. It is **not backfillable**: only bids placed from this version on appear in
> View Bids.

## Reliability and recovery

Bids and purchases reserve the listing before charging. Expiry checks the current deadline and
funded leader under the same reservation. Closing an auction saves its outcome, collection item,
and seller payment obligation in one database transaction. Refunds and seller payments remain
queued until successfully processed; confirmed failures are retried.

Items selected in the sell menu enter persistent custody. Collection claims retain the saved
item until inventory delivery is acknowledged. If a crash leaves a Vault payment or inventory
change uncertain, the exchange is held for staff review rather than automatically repeated.

See [the recovery and upgrade guide](docs/RECOVERY.md) for `/ah recovery`, console reconciliation,
shared-server upgrades, guarantees and limitations. Stop and upgrade **all** servers sharing the
database together. Test the update on staging with your economy and inventory plugins first.

## PlaceholderAPI

Registered under the `royalauctions` identifier (auto-registers when PlaceholderAPI is present).

- Server: `active`, `min_price`, `fee_percent`, `tax_percent`.
- The player's own, for someone online and at most 10 seconds old: `max_listings`, `listings`, `bids`,
  `winning`, `outbid`, `collect_items`, `earnings`.

## Admin commands

All need `royalauctions.admin` and work from the console.

| Command | What it does |
| --- | --- |
| `/ah admin view <player> [page]` | Lists a player's active listings with their ids |
| `/ah admin remove <id>` | Takes a listing down, refunds the leading bid and returns the item to the seller's collection |
| `/ah admin remove <id> delete confirm` | The same, but the item is deleted. Its data is written to the server log |
| `/ah admin remove-all <player\|*> confirm` | Takes down every listing of a player, or of everyone, returning the items |
| `/ah admin ban [item]` / `unban <item>` / `bans` | Items nobody may list, on top of `listings.banned-items`. Shared by servers on one database |
| `/ah admin unbind <player> <profile> confirm` | With [RoyalSkyblock profiles](#royalskyblock-profiles-and-ironman): moves what a player still has on profiles that are not theirs any more to the named one. Not for someone who just left a coop, whose members may still claim it |
| `/ah admin old-data [player]` | Lists players with things from before RoyalSkyblock, or moves one player's to their profile |
| `/ah admin skyblock-removed confirm` | RoyalSkyblock was removed for good: the auction house is per player again from the next start |
| `/ah admin unbind <player> confirm` | After that: gives a player what they had on each of their profiles |

A banned item is also refused inside a shulker box or bundle. Listings already up stay until removed.

## NPCs (Citizens)

`/ah` takes no arguments, so an NPC just runs it:

```
/npc create Auctioneer
/npc command add ah
/npc command cooldown 2
```

The command **must run as the player** (Citizens' default — `player: true`). `/ah` is player-only, so
an NPC set to run it as console will just print "player only".

---

## Quests and battle passes (libreforge)

With libreforge on the server, these triggers work in EcoQuests, EcoSkills, EcoBattlepass and every other
plugin that uses it:

| Trigger | Fires for |
|---|---|
| `auction_list` | A player whose listing went up |
| `auction_bid` | A player whose bid was accepted |
| `auction_sell` | The seller of a listing that sold |
| `auction_buy` | The buyer of a listing, or the winner of an auction |

`value` is the size of the stack, `alt_value` the price (for `auction_bid`, the bid), `text` the item's id
(`minecraft:diamond`, `ecoitems:brazen_sword`) and `item` the item. They only fire while the player is online on
the server where it happened, so a sale to someone offline doesn't count. A leader raising their own bid fires
`auction_bid` with the whole new bid, so don't add up `alt_value` over several bids.

---

## Building

```bash
mvn package                # tests + target/RoyalAuctions.jar
```

Java 21, Maven. `eco` is a `provided` dependency resolved from the Auxilor repo. Versioning is
`year.week.revision` (e.g. `2026.28.1`), matching the eco suite's numbering.

---

## Gotchas

- **Paper 26.2 requires Java 25** to *run*, even though the plugin targets Java 21 bytecode.
- **A running JVM keeps old plugin classes** even after you replace the jar — fully stop the server
  before testing a new build.
- **EcoItems' lookup namespace is `ecoitems:` (plural)**, not `ecoitem:`.
- **Vanilla item ids** (`minecraft:diamond`) are resolved via Bukkit, not eco — eco's lookup doesn't
  reliably handle the `minecraft:` namespace.
- The plugin **waits** for a Vault economy provider rather than disabling if one isn't registered
  when it enables. Vault being a hard dependency says nothing about the *economy plugin*, which is
  separate and can register later; disabling would mean the plugin silently kills itself purely
  because of plugin load order.

## Legacy payment receipts

Existing file-based payouts and refunds remain recoverable after upgrading. New exchanges use
the database journal above. See [legacy payment recovery notes](docs/payment-recovery.md).
