<p align="center">
  <a href="https://github.com/SurfacePHP/surface"><img src="docs/banner.svg" alt="SurfacePHP In-App Purchases" width="100%"></a>
</p>

<p align="center"><strong>StoreKit and Google Play Billing for SurfacePHP</strong></p>

<p align="center"><a href="LICENSE">MIT</a> · <a href="https://opencollective.com/surfacephp">Sponsor SurfacePHP</a></p>

Plugin for custom mobile builds (SurfacePHP 0.5.0+). Uses
Google Play Billing 8.3.0 and Apple's original StoreKit Objective-C API.
The Apple API is deprecated from iOS 18. Surface Go cannot load this package.

```sh
# Run inside your project with the private catalog configured.
surface plugin add in-app-purchases
```

Configure products in Play Console or App Store Connect using your actual app
identifier. Enable In-App Purchase on the Apple app ID. Install a signed test
build through the appropriate store testing channel. Use license testers or
sandbox accounts.

## Product selection

```php
use Surface\InAppPurchases\InAppPurchases;

InAppPurchases::product('pro', subscription: true)->then($showPlans, $failed);
```

All methods return a `NativeRequest`. Supply closures and handle synchronous
exceptions too. Run one operation at a time. For one-time items omit
`subscription: true`. The response contains `id`, `title`, `description`
and `offers`. Show store-provided prices. Google subscription offers contain
`basePlan`, optional `offerId`, and `phases` with `price`, `currency`, ISO
period, cycle count and Play recurrence mode. One-time offers have a price
and currency. Apple returns the regular price, currency and optional period.
Apple promotional offers and subscription plan changes are unsupported.
On Apple, `subscription: true` selects auto-renewable products with a
subscription period. A mismatched product type returns `product_unavailable`.

```php
// Only after the user selects the displayed offer and confirms the purchase.
InAppPurchases::buy('pro', subscription: true, offerToken: $offer['offerToken'] ?? null)
    ->then($reviewTransaction, $failed);
```

On Android pass the selected offer token whenever present. An expired or
unrecognized token requires a fresh lookup and selection. Omit it on iOS.

Rebuild the Android client on upgrade. The PHP signatures are unchanged.
`invalid_product` and `invalid_token` reject malformed input before connecting.
Handle `product_unavailable`, `offer_required_or_expired`, `no_presenter`,
`busy`, `billing_unavailable`, `billing_error_<code>` and `disconnected`.
An empty or unrelated purchase callback returns `reconcile_first`. A malformed
purchase or a mismatched consumption token returns `invalid_transaction`.
Refresh ownership after either error. Requests close their Billing connection
at completion, on host destruction or after 270 seconds (`timeout`).

Rebuild both Apple clients. Purchase and restore require a foreground app.
An Apple timeout releases the PHP request, but StoreKit can still complete
the payment or restore later. Use `reconcile()` on resume. A new purchase of
the same item or another restore can return `reconcile_first` while the old
operation is outstanding. StoreKit 1 supplies no request ID for restores;
wait for its completion before retrying. Never retry a purchase automatically.
`finish_failed` leaves fulfillment records intact; reconcile before retrying
`finish()`. Shutdown removes the observer and fails the open request with
`host_closed`. Only failed transactions are finished automatically.

## Verification and recovery

1. Call `InAppPurchases::reconcile()` at startup and on resume. It returns current
   Play purchases or unfinished StoreKit transactions. Use `restore()` for
   an explicit Restore Purchases button. It can prompt for Apple sign-in.
   Both return lists. `buy()` returns a single transaction.
2. Treat `pending` and `unknown` as unpaid. Never fulfill or finish them.
   `cancelled` is an error. After a timeout, disconnect, `already_owned`
   or `reconcile_first`, reconcile before offering another purchase.
3. For `purchased` and `restored`, send the `store`, `products`, `quantity`,
   `token`, and `originalTransactionId` when present to your authenticated
   backend over HTTPS. Never log purchase tokens. These fields are untrusted.
   Verify with the Google Play Developer API or App Store Server API. On Apple
   use the original transaction ID for restored purchases. Check app identity,
   account ownership, products, quantity, revocation and subscription expiry.
   A restored transaction alone does not establish a current subscription.
4. Commit fulfillment exactly once using verified store identifiers. Then
   call `InAppPurchases::finish($token)` with the **current** transaction token.
   On Apple this removes the transaction from the queue. On Play it acknowledges
   the purchase; skip acknowledgment if already acknowledged or completed on
   your backend. For consumables call `finish($token, consumable: true)` to
   consume on Play. Never consume a subscription. Retry failed completion
   without granting the purchase twice.
5. Maintain ongoing access on the backend using store notifications and
   periodic checks. Consumed items cannot be recovered from the store.

## Checks

```sh
php tests/contract.php /path/to/surface/autoload.php
bash tests/mobile.sh /path/to/surface
```

The contract test uses a fake host. Mobile checks validate both manifests,
compile an Android fixture with `ANDROID_HOME` and `GRADLE` set, and syntax
check StoreKit on macOS with Xcode. Before release exercise actual sandbox
purchase, cancellation, delayed approval, restart before finish, restore,
repeat consumable purchase, subscription expiration and refunds.


## Desktop support

Windows packaged Store apps only. Use Microsoft Store IDs for durable add-ons. The token is a product reference, never proof of payment. Verify ownership via Microsoft Store collections on your server. finish checks current ownership; durables have no acknowledgement step. Consumables, promotional offers and subscription-specific workflows are unsupported. Purchase UI needs a foreground Store-associated app.


## macOS desktop

Build `bash native/macos/build.sh /absolute/path/libsurface_plugin_in_app_purchases.dylib` for macOS 13+. Use a Mac App Store build and StoreKit sandbox account. Uses the same StoreKit 1 queue, server verification and explicit finish policy as iOS.
