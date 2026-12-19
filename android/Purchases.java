package dev.surfacephp.plugins.purchases;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import com.android.billingclient.api.*;
import dev.surfacephp.app.SurfacePlugin;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public final class Purchases implements SurfacePlugin {
    private Request active;

    @Override public void call(Activity host, String op, JSONObject args, Consumer<JSONObject> done) {
        if (active != null) { done.accept(envelope(null, "busy")); return; }
        active = new Request(host, op, args, done);
        active.start();
    }

    private static JSONObject envelope(Object value, String error) {
        try {
            return error == null ? new JSONObject().put("ok", true).put("value", value)
                    : new JSONObject().put("ok", false).put("error", error);
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static JSONObject transaction(Purchase purchase) throws JSONException {
        int state = purchase.getPurchaseState();
        return new JSONObject().put("store", "google")
                .put("products", new JSONArray(purchase.getProducts()))
                .put("token", purchase.getPurchaseToken())
                .put("quantity", purchase.getQuantity())
                .put("acknowledged", purchase.isAcknowledged())
                .put("state", state == Purchase.PurchaseState.PURCHASED ? "purchased"
                        : state == Purchase.PurchaseState.PENDING ? "pending" : "unknown");
    }

    private static JSONObject product(ProductDetails item) throws JSONException {
        JSONArray offers = new JSONArray();
        if (item.getSubscriptionOfferDetails() != null) {
            for (ProductDetails.SubscriptionOfferDetails offer : item.getSubscriptionOfferDetails()) {
                JSONArray phases = new JSONArray();
                for (ProductDetails.PricingPhase phase : offer.getPricingPhases().getPricingPhaseList()) {
                    phases.put(new JSONObject().put("price", phase.getFormattedPrice())
                            .put("currency", phase.getPriceCurrencyCode())
                            .put("period", phase.getBillingPeriod()).put("cycles", phase.getBillingCycleCount())
                            .put("recurrence", phase.getRecurrenceMode()));
                }
                offers.put(new JSONObject().put("basePlan", offer.getBasePlanId())
                        .put("offerId", offer.getOfferId()).put("offerToken", offer.getOfferToken())
                        .put("phases", phases));
            }
        }
        if (item.getOneTimePurchaseOfferDetailsList() != null) {
            for (ProductDetails.OneTimePurchaseOfferDetails offer : item.getOneTimePurchaseOfferDetailsList()) {
                offers.put(new JSONObject().put("offerToken", offer.getOfferToken())
                        .put("option", offer.getPurchaseOptionId()).put("price", offer.getFormattedPrice())
                        .put("currency", offer.getPriceCurrencyCode()));
            }
        }
        return new JSONObject().put("id", item.getProductId()).put("title", item.getName())
                .put("description", item.getDescription()).put("offers", offers);
    }

    private final class Request implements BillingClientStateListener, PurchasesUpdatedListener {
        final Activity host;
        final String op;
        final JSONObject args;
        final Consumer<JSONObject> done;
        final Handler main = new Handler(Looper.getMainLooper());
        final Runnable timeout = () -> complete(null, "timeout");
        BillingClient client;
        boolean launched;

        Request(Activity host, String op, JSONObject args, Consumer<JSONObject> done) {
            this.host = host;
            this.op = op;
            this.args = args;
            this.done = done;
        }

        void start() {
            main.postDelayed(timeout, 270000);
            try {
                client = BillingClient.newBuilder(host).setListener(this)
                        .enablePendingPurchases(PendingPurchasesParams.newBuilder()
                                .enableOneTimeProducts().enablePrepaidPlans().build()).build();
                client.startConnection(this);
            } catch (RuntimeException error) {
                complete(null, "billing_unavailable");
            }
        }

        void complete(Object value, String error) {
            if (active != this) return;
            active = null;
            main.removeCallbacks(timeout);
            if (client != null) client.endConnection();
            done.accept(envelope(value, error));
        }

        boolean ok(BillingResult result) {
            if (active != this) return false;
            int code = result.getResponseCode();
            if (code == BillingClient.BillingResponseCode.OK) return true;
            complete(null, code == BillingClient.BillingResponseCode.USER_CANCELED ? "cancelled"
                    : code == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED ? "already_owned"
                    : "billing_error_" + code);
            return false;
        }

        @Override public void onBillingServiceDisconnected() {
            main.post(() -> complete(null, "disconnected"));
        }

        @Override public void onBillingSetupFinished(BillingResult result) {
            main.post(() -> {
                if (!ok(result)) return;
                switch (op) {
                    case "product":
                    case "buy": lookup(); break;
                    case "restore":
                    case "reconcile": owned("inapp", new JSONArray()); break;
                    case "finish": finish(); break;
                    default: complete(null, "unknown_operation");
                }
            });
        }

        void lookup() {
            String id = args.optString("id");
            String type = args.optString("type");
            if (id.isEmpty() || !("inapp".equals(type) || "subs".equals(type))) {
                complete(null, "invalid_product"); return;
            }
            QueryProductDetailsParams.Product query = QueryProductDetailsParams.Product.newBuilder()
                    .setProductId(id).setProductType(type).build();
            client.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder()
                    .setProductList(Collections.singletonList(query)).build(), (result, response) -> main.post(() -> {
                if (!ok(result)) return;
                for (ProductDetails item : response.getProductDetailsList()) {
                    if (!id.equals(item.getProductId())) continue;
                    try {
                        JSONObject details = product(item);
                        if ("product".equals(op)) complete(details, null);
                        else launch(item, details.getJSONArray("offers"));
                    } catch (JSONException | RuntimeException error) {
                        complete(null, "invalid_product");
                    }
                    return;
                }
                complete(null, "product_unavailable");
            }));
        }

        void launch(ProductDetails item, JSONArray offers) throws JSONException {
            if (host.isFinishing() || host.isDestroyed()) { complete(null, "no_presenter"); return; }
            String token = args.optString("offerToken");
            boolean found = false;
            for (int i = 0; i < offers.length(); i++) {
                if (token.equals(offers.getJSONObject(i).optString("offerToken"))) found = true;
            }
            if (!found) { complete(null, "offer_required_or_expired"); return; }
            BillingFlowParams.ProductDetailsParams.Builder params =
                    BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(item);
            if (!token.isEmpty()) params.setOfferToken(token);
            launched = true;
            ok(client.launchBillingFlow(host, BillingFlowParams.newBuilder()
                    .setProductDetailsParamsList(Collections.singletonList(params.build())).build()));
        }

        @Override public void onPurchasesUpdated(BillingResult result, List<Purchase> purchases) {
            main.post(() -> {
                if (!launched || !ok(result) || purchases == null) return;
                for (Purchase purchase : purchases) {
                    if (!purchase.getProducts().contains(args.optString("id"))) continue;
                    try {
                        complete(transaction(purchase), null);
                    } catch (JSONException invalid) {
                        complete(null, "invalid_transaction");
                    }
                    return;
                }
            });
        }

        void owned(String type, JSONArray transactions) {
            client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(type).build(),
                    (result, purchases) -> main.post(() -> {
                if (!ok(result)) return;
                try {
                    for (Purchase purchase : purchases) transactions.put(transaction(purchase));
                } catch (JSONException invalid) {
                    complete(null, "invalid_transaction"); return;
                }
                if ("inapp".equals(type)) owned("subs", transactions);
                else complete(transactions, null);
            }));
        }

        void finish() {
            String token = args.optString("token");
            if (token.isEmpty()) { complete(null, "invalid_token"); return; }
            if (args.optBoolean("consumable")) {
                client.consumeAsync(ConsumeParams.newBuilder().setPurchaseToken(token).build(),
                        (result, ignored) -> main.post(() -> { if (ok(result)) complete(true, null); }));
            } else {
                client.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build(),
                        result -> main.post(() -> { if (ok(result)) complete(true, null); }));
            }
        }
    }
}
