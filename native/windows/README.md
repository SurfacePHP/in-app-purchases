Windows packaged Store apps only. Use Microsoft Store IDs for durable add-ons. The token is a product reference, never proof of payment. Verify ownership via Microsoft Store collections on your server. finish checks current ownership; durables have no acknowledgement step. Consumables, promotional offers and subscription-specific workflows are unsupported. Purchase UI needs a foreground Store-associated app.

Build with `cargo build --release --manifest-path native/windows/Cargo.toml`. Install the library in the SDK plugin cache for this target.
