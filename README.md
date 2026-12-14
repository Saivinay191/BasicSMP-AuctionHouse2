# BasicSMP AuctionHouse 2.0 — MVP source

This is an early **MVP source project**, not an installable JAR. It provides:
- `/ah sell <starting-price> <hours>` (hours allowed: 1, 6, 12, 24, 48)
- `/ah list`
- `/ah bid <id> <amount>`
- `/ah cancel <id>` (only before the first bid)
- SQLite persistence for active auctions
- Vault economy integration, 5% default minimum bid increment, 1-coin minimum increment, configurable tax
- Seller cannot bid on their own auction

## Build
Requires Java 21 and Maven:
`mvn clean package`

Copy `target/auctionhouse2-0.1.0.jar` to the server's `plugins` folder. Keep Vault and EssentialsX installed.

## Important MVP limitations — do not use on a live economy yet
This is a first code milestone, not the complete agreed production release:
- It does **not** yet implement crash-safe escrow transactions or a reconciliation ledger.
- It does **not** yet implement anti-sniping.
- Offline winner/seller item delivery is logged for staff follow-up, not automatically mailed.
- The economy API and SQLite are not one atomic transaction. A crash during bidding/settlement can require manual reconciliation.
- The GUI, admin price table, mailbox, and full recovery workflow are not implemented.
- Compile and test on a staging server before live use. Do not replace the existing AuctionHouse plugin yet.

The code targets Paper 26.3 API (build 277 stable) and Java 25. This project is now configured for Paper 26.3 build 277 stable and Java 25. Paper 26.x requires Java 25 or newer.


## Build using GitHub Actions (no local Maven/JDK setup)
1. Create a new empty GitHub repository.
2. Extract this ZIP and upload all files/folders (including the hidden `.github` folder) to the repository.
3. Open the repository's **Actions** tab.
4. Select **Build AuctionHouse 2.0** and click **Run workflow**.
5. When it finishes, open the run and download the `BasicSMP-AuctionHouse2` artifact.

The workflow builds with Java 25 and Maven on GitHub-hosted runners. A successful CI build only proves compilation; the plugin still needs staging-server tests and the limitations above still apply.
