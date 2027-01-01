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
    private boolean destroyed;
    private enum Stage { CONNECT, DETAILS, PURCHASE, ONE_TIME, SUBSCRIPTIONS, FINISH }

    private static boolean validId(Object value) {
        return value instanceof String && ((String)value).matches("[A-Za-z0-9_.-]{1,255}");
    }

    private static boolean validToken(Object value) {
        return value instanceof String && ((String)value).matches("[!-~]{1,8192}");
    }

    private static String validate(String op, JSONObject args) {
        switch (op) {
            case "product":
            case "buy":
                if (!validId(args.opt("id")) || !("inapp".equals(args.opt("type")) || "subs".equals(args.opt("type"))))
                    return "invalid_product";
                return args.has("offerToken") && !validToken(args.opt("offerToken")) ? "invalid_token" : null;
            case "restore":
            case "reconcile": return null;
            case "finish":
                return validToken(args.opt("token")) && args.opt("consumable") instanceof Boolean ? null : "invalid_token";
            default: return "unknown_operation";
        }
    }

    @Override public void onHostDestroyed() {
        destroyed = true;
        if (active != null) active.complete(null, "cancelled");
    }

    @Override public void call(Activity host, String op, JSONObject args, Consumer<JSONObject> done) {
        if (destroyed) { done.accept(envelope(null, "cancelled")); return; }
        if (active != null) { done.accept(envelope(null, "busy")); return; }
        String error = validate(op, args);
        if (error != null) { done.accept(envelope(null, error)); return; }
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
        if (purchase == null || purchase.getProducts() == null || purchase.getProducts().isEmpty()
                || !validToken(purchase.getPurchaseToken()) || purchase.getQuantity() < 1)
            throw new JSONException("Invalid transaction");
        for (String id : purchase.getProducts()) {
            if (!validId(id)) throw new JSONException("Invalid product");
        }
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
        Activity host;
        final String op;
        JSONObject args;
        Consumer<JSONObject> done;
        final Handler main = new Handler(Looper.getMainLooper());
        final Runnable timeout = () -> complete(null, "timeout");
        BillingClient client;
        Stage stage = Stage.CONNECT;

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
            } catch (RuntimeException | LinkageError error) {
                complete(null, "billing_unavailable");
            }
        }

        void complete(Object value, String error) {
            if (active != this) return;
            active = null;
            main.removeCallbacks(timeout);
            Consumer<JSONObject> callback = done;
            done = null;
            host = null;
            args = null;
            try {
                if (client != null) client.endConnection();
            } catch (RuntimeException | LinkageError ignored) {
                // Preserve the result even if the store has already disconnected.
            }
            client = null;
            callback.accept(envelope(value, error));
        }

        boolean ok(BillingResult result) {
            if (active != this) return false;
            if (result == null) { complete(null, "billing_unavailable"); return false; }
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
                if (stage != Stage.CONNECT || !ok(result)) return;
                try {
                    switch (op) {
                        case "product":
                        case "buy": lookup(); break;
                        case "restore":
                        case "reconcile": owned("inapp", new JSONArray()); break;
                        case "finish": finish(); break;
                        default: complete(null, "unknown_operation");
                    }
                } catch (RuntimeException | LinkageError error) {
                    complete(null, "billing_unavailable");
                }
            });
        }

        void lookup() {
            String id = args.optString("id");
            String type = args.optString("type");
            stage = Stage.DETAILS;
            QueryProductDetailsParams.Product query = QueryProductDetailsParams.Product.newBuilder()
                    .setProductId(id).setProductType(type).build();
            client.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder()
                    .setProductList(Collections.singletonList(query)).build(), (result, response) -> main.post(() -> {
                if (stage != Stage.DETAILS || !ok(result)) return;
                try {
                    for (ProductDetails item : response.getProductDetailsList()) {
                        if (!id.equals(item.getProductId()) || !type.equals(item.getProductType())) continue;
                        JSONObject details = product(item);
                        if ("product".equals(op)) complete(details, null);
                        else launch(item, details.getJSONArray("offers"));
                        return;
                    }
                    complete(null, "product_unavailable");
                } catch (JSONException | RuntimeException | LinkageError error) {
                    complete(null, stage == Stage.PURCHASE ? "reconcile_first" : "invalid_product");
                }
            }));
        }

        void launch(ProductDetails item, JSONArray offers) throws JSONException {
            if (host.isFinishing() || host.isDestroyed() || !host.hasWindowFocus()) {
                complete(null, "no_presenter"); return;
            }
            String token = args.optString("offerToken");
            boolean found = false;
            for (int i = 0; i < offers.length(); i++) {
                if (token.equals(offers.getJSONObject(i).optString("offerToken"))) found = true;
            }
            if (!found) { complete(null, "offer_required_or_expired"); return; }
            BillingFlowParams.ProductDetailsParams.Builder params =
                    BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(item);
            if (!token.isEmpty()) params.setOfferToken(token);
            stage = Stage.PURCHASE;
            ok(client.launchBillingFlow(host, BillingFlowParams.newBuilder()
                    .setProductDetailsParamsList(Collections.singletonList(params.build())).build()));
        }

        @Override public void onPurchasesUpdated(BillingResult result, List<Purchase> purchases) {
            main.post(() -> {
                if (stage != Stage.PURCHASE || !ok(result)) return;
                if (purchases == null) { complete(null, "reconcile_first"); return; }
                try {
                    for (Purchase purchase : purchases) {
                        if (!purchase.getProducts().contains(args.optString("id"))) continue;
                        complete(transaction(purchase), null);
                        return;
                    }
                    complete(null, "reconcile_first");
                } catch (JSONException | RuntimeException invalid) {
                    complete(null, "invalid_transaction");
                }
            });
        }

        void owned(String type, JSONArray transactions) {
            Stage expected = "inapp".equals(type) ? Stage.ONE_TIME : Stage.SUBSCRIPTIONS;
            stage = expected;
            client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(type).build(),
                    (result, purchases) -> main.post(() -> {
                if (stage != expected || !ok(result)) return;
                try {
                    for (Purchase purchase : purchases) transactions.put(transaction(purchase));
                } catch (JSONException | RuntimeException invalid) {
                    complete(null, "invalid_transaction"); return;
                }
                if (expected == Stage.SUBSCRIPTIONS) { complete(transactions, null); return; }
                try { owned("subs", transactions); }
                catch (RuntimeException | LinkageError failure) { complete(null, "billing_unavailable"); }
            }));
        }

        void finish() {
            stage = Stage.FINISH;
            String token = args.optString("token");
            if (args.optBoolean("consumable")) {
                client.consumeAsync(ConsumeParams.newBuilder().setPurchaseToken(token).build(),
                        (result, consumed) -> main.post(() -> {
                            if (ok(result)) complete(true, token.equals(consumed) ? null : "invalid_transaction");
                        }));
            } else {
                client.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build(),
                        result -> main.post(() -> { if (ok(result)) complete(true, null); }));
            }
        }
    }
}
