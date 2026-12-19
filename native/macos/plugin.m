#import <AppKit/AppKit.h>
#define PLUGIN_ID "in_app_purchases"
#include "abi.h"
#include "requests.h"
typedef void (^SurfaceCompletion)(id,NSString *);
static void invoke(NSString *,NSDictionary *,SurfaceCompletion);
static NSDictionary *dispatch(NSString *op, NSDictionary *args) {
    return submit(op, args, ^(NSString *token) {
        invoke(op,args,^(id value,NSString *reason) {
            finish_request(token, reason ? failure(reason) : success(value));
        });
    });
}
#import <StoreKit/StoreKit.h>

// Keep the queue observer alive between PHP calls. Never finish paid transactions
// here: the application must first verify them and commit fulfillment.
@interface SurfacePurchases : NSObject <SKProductsRequestDelegate, SKPaymentTransactionObserver>
@property(nonatomic, strong) SKProductsRequest *lookup;
@property(nonatomic, copy) SurfaceCompletion completion;
@property(nonatomic, copy) NSString *operation;
@property(nonatomic, copy) NSString *productID;
@property(nonatomic) BOOL buying;
@property(nonatomic) NSUInteger generation;
@end

@implementation SurfacePurchases
- (instancetype)init {
    if ((self = [super init])) {
        [[SKPaymentQueue defaultQueue] addTransactionObserver:self];
    }
    return self;
}

- (void)resolve:(id)value error:(NSString *)error {
    SurfaceCompletion done = self.completion;
    self.completion = nil;
    self.lookup.delegate = nil;
    [self.lookup cancel];
    self.lookup = nil;
    self.operation = nil;
    self.productID = nil;
    self.buying = NO;
    if (done) done(value, error);
}

- (NSDictionary *)transaction:(SKPaymentTransaction *)tx {
    NSString *state;
    switch (tx.transactionState) {
        case SKPaymentTransactionStatePurchased: state = @"purchased"; break;
        case SKPaymentTransactionStateRestored: state = @"restored"; break;
        case SKPaymentTransactionStateDeferred: state = @"pending"; break;
        default: return nil;
    }
    NSMutableDictionary *value = [@{
        @"store": @"apple", @"state": state,
        @"products": @[tx.payment.productIdentifier], @"quantity": @(tx.payment.quantity)
    } mutableCopy];
    if (tx.transactionIdentifier.length) value[@"token"] = tx.transactionIdentifier;
    if (tx.originalTransaction.transactionIdentifier.length) {
        value[@"originalTransactionId"] = tx.originalTransaction.transactionIdentifier;
    }
    return value;
}

- (NSArray *)transactions {
    NSMutableArray *items = [NSMutableArray array];
    for (SKPaymentTransaction *tx in [SKPaymentQueue defaultQueue].transactions) {
        NSDictionary *item = [self transaction:tx];
        if (item) [items addObject:item];
    }
    return items;
}

- (void)call:(NSString *)op args:(NSDictionary *)args done:(SurfaceCompletion)done {
    if (self.completion) { done(nil, @"busy"); return; }
    SKPaymentQueue *queue = [SKPaymentQueue defaultQueue];
    if ([op isEqualToString:@"reconcile"]) { done([self transactions], nil); return; }
    if ([op isEqualToString:@"finish"]) {
        for (SKPaymentTransaction *tx in queue.transactions) {
            if ((tx.transactionState == SKPaymentTransactionStatePurchased ||
                 tx.transactionState == SKPaymentTransactionStateRestored) &&
                [tx.transactionIdentifier isEqual:args[@"token"]]) {
                [queue finishTransaction:tx];
                done(@YES, nil);
                return;
            }
        }
        done(nil, @"transaction_unavailable");
        return;
    }
    BOOL restore = [op isEqualToString:@"restore"];
    BOOL buy = [op isEqualToString:@"buy"];
    if (!restore && !buy && ![op isEqualToString:@"product"]) {
        done(nil, @"unknown_operation"); return;
    }
    NSString *identifier = args[@"id"];
    if (!restore && (![identifier isKindOfClass:NSString.class] || !identifier.length)) {
        done(nil, @"invalid_product"); return;
    }
    if (buy) {
        if (args[@"offerToken"]) { done(nil, @"unsupported_offer"); return; }
        if (![SKPaymentQueue canMakePayments]) { done(nil, @"payments_disabled"); return; }
        for (SKPaymentTransaction *tx in queue.transactions) {
            if ([tx.payment.productIdentifier isEqual:identifier]) {
                done(nil, @"reconcile_first"); return;
            }
        }
    }
    self.completion = done;
    self.operation = op;
    self.productID = identifier;
    self.generation++;
    NSUInteger generation = self.generation;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 270 * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
        if (self.generation == generation && self.completion) [self resolve:nil error:@"timeout"];
    });
    if (restore) {
        [queue restoreCompletedTransactions];
    } else {
        self.lookup = [[SKProductsRequest alloc] initWithProductIdentifiers:[NSSet setWithObject:identifier]];
        self.lookup.delegate = self;
        [self.lookup start];
    }
}

- (void)request:(SKRequest *)request didFailWithError:(NSError *)error {
    dispatch_async(dispatch_get_main_queue(), ^{
        if (request == self.lookup) [self resolve:nil error:@"lookup_failed"];
    });
}

- (void)productsRequest:(SKProductsRequest *)request didReceiveResponse:(SKProductsResponse *)response {
    dispatch_async(dispatch_get_main_queue(), ^{
        if (request != self.lookup) return;
        self.lookup = nil;
        SKProduct *item = response.products.firstObject;
        if (![item.productIdentifier isEqual:self.productID]) {
            [self resolve:nil error:@"product_unavailable"]; return;
        }
        if ([self.operation isEqualToString:@"buy"]) {
            self.buying = YES;
            [[SKPaymentQueue defaultQueue] addPayment:[SKPayment paymentWithProduct:item]];
            return;
        }
        NSNumberFormatter *format = [NSNumberFormatter new];
        format.numberStyle = NSNumberFormatterCurrencyStyle;
        format.locale = item.priceLocale;
        NSMutableDictionary *offer = [@{
            @"price": [format stringFromNumber:item.price] ?: item.price.stringValue,
            @"currency": item.priceLocale.currencyCode ?: @""
        } mutableCopy];
        SKProductSubscriptionPeriod *period = item.subscriptionPeriod;
        if (period.numberOfUnits) {
            NSArray *units = @[@"D", @"W", @"M", @"Y"];
            if (period.unit < units.count) {
                offer[@"period"] = [NSString stringWithFormat:@"P%lu%@", (unsigned long)period.numberOfUnits,
                                     units[period.unit]];
            }
        }
        [self resolve:@{@"id": item.productIdentifier, @"title": item.localizedTitle ?: @"",
                        @"description": item.localizedDescription ?: @"", @"offers": @[offer]} error:nil];
    });
}

- (void)paymentQueue:(SKPaymentQueue *)queue updatedTransactions:(NSArray<SKPaymentTransaction *> *)transactions {
    for (SKPaymentTransaction *tx in transactions) {
        BOOL matches = self.buying && [tx.payment.productIdentifier isEqual:self.productID];
        if (tx.transactionState == SKPaymentTransactionStateFailed) {
            BOOL cancelled = [tx.error.domain isEqual:SKErrorDomain] && tx.error.code == SKErrorPaymentCancelled;
            [queue finishTransaction:tx];
            if (matches) [self resolve:nil error:(cancelled ? @"cancelled" : @"payment_failed")];
        } else if (matches && (tx.transactionState == SKPaymentTransactionStatePurchased ||
                               tx.transactionState == SKPaymentTransactionStateDeferred)) {
            [self resolve:[self transaction:tx] error:nil];
        }
    }
}

- (void)paymentQueueRestoreCompletedTransactionsFinished:(SKPaymentQueue *)queue {
    if ([self.operation isEqualToString:@"restore"]) [self resolve:[self transactions] error:nil];
}

- (void)paymentQueue:(SKPaymentQueue *)queue restoreCompletedTransactionsFailedWithError:(NSError *)error {
    if (![self.operation isEqualToString:@"restore"]) return;
    BOOL cancelled = [error.domain isEqual:SKErrorDomain] && error.code == SKErrorPaymentCancelled;
    [self resolve:nil error:(cancelled ? @"cancelled" : @"restore_failed")];
}
@end

static void invoke(NSString *op, NSDictionary *args, SurfaceCompletion done) {
    static SurfacePurchases *store;
    if (!store) store = [SurfacePurchases new];
    [store call:op args:args done:done];
}
