#import <StoreKit/StoreKit.h>
#import <TargetConditionals.h>

// All observer state belongs to the main queue. A PHP timeout ends the
// request, but cannot withdraw a submitted payment or an untagged restore.
static BOOL storeForeground(void) {
#if TARGET_OS_IOS
    return UIApplication.sharedApplication.applicationState == UIApplicationStateActive;
#else
    return NSApp.isActive;
#endif
}

static BOOL storeString(id value, NSString *pattern, NSUInteger maximum) {
    if (![value isKindOfClass:NSString.class] || ![value length] || [value length] > maximum) return NO;
    NSRange match = [value rangeOfString:pattern options:NSRegularExpressionSearch];
    return match.location == 0 && match.length == [value length];
}

static BOOL storeProduct(id value) {
    return storeString(value, @"\\A[A-Za-z0-9_.-]+\\z", 255);
}

static BOOL storeToken(id value) {
    return storeString(value, @"\\A[!-~]+\\z", 8192);
}

static BOOL storeCancelled(NSError *error) {
    return [error.domain isEqual:SKErrorDomain] && error.code == SKErrorPaymentCancelled;
}

@interface SurfacePurchases : NSObject <SKProductsRequestDelegate, SKPaymentTransactionObserver>
@property(nonatomic, strong) SKProductsRequest *lookup;
@property(nonatomic, strong) SKPaymentQueue *queue;
@property(nonatomic, strong) NSMutableSet<NSString *> *submittedIDs;
@property(nonatomic, copy) SurfaceCompletion completion;
@property(nonatomic, copy) NSString *operation, *productID;
@property(nonatomic) BOOL buying, subscription, restoring;
@property(nonatomic) NSUInteger generation;
- (void)stop:(NSNotification *)note;
@end

static SurfacePurchases *purchaseStore;

@implementation SurfacePurchases
- (instancetype)init {
    if ((self = [super init])) {
        self.queue = SKPaymentQueue.defaultQueue;
        if (!self.queue) return nil;
        self.submittedIDs = [NSMutableSet set];
        [self.queue addTransactionObserver:self];
#if TARGET_OS_IOS
        [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(stop:)
            name:UIApplicationWillTerminateNotification object:nil];
#endif
    }
    return self;
}

- (void)resolve:(id)value error:(NSString *)error {
    SurfaceCompletion done = self.completion;
    if (!done) return;
    self.completion = nil;
    SKProductsRequest *request = self.lookup;
    self.lookup = nil;
    self.operation = nil;
    self.productID = nil;
    self.buying = NO;
    @try {
        request.delegate = nil;
        [request cancel];
    } @catch (NSException *exception) {}
    done(error ? nil : value, error);
}

- (void)stop:(NSNotification *)note {
    if (!self.queue) return;
    SKPaymentQueue *queue = self.queue;
    self.queue = nil;
    [NSNotificationCenter.defaultCenter removeObserver:self];
    @try { [queue removeTransactionObserver:self]; }
    @catch (NSException *exception) {}
    if (purchaseStore == self) purchaseStore = nil;
    [self resolve:nil error:@"host_closed"];
}

- (NSDictionary *)transaction:(SKPaymentTransaction *)tx {
    NSString *state;
    switch (tx.transactionState) {
        case SKPaymentTransactionStatePurchased: state = @"purchased"; break;
        case SKPaymentTransactionStateRestored: state = @"restored"; break;
        case SKPaymentTransactionStateDeferred: state = @"pending"; break;
        default: return nil;
    }
    NSString *product = tx.payment.productIdentifier;
    NSString *token = tx.transactionIdentifier;
    NSString *original = tx.originalTransaction.transactionIdentifier;
    if (!storeProduct(product) || tx.payment.quantity < 1 || tx.payment.quantity > 10 ||
        ((token || tx.transactionState != SKPaymentTransactionStateDeferred) && !storeToken(token)) ||
        ((original || tx.transactionState == SKPaymentTransactionStateRestored) && !storeToken(original))) return nil;
    NSMutableDictionary *value = [@{@"store":@"apple", @"state":state,
        @"products":@[product], @"quantity":@(tx.payment.quantity)} mutableCopy];
    if (token) value[@"token"] = token;
    if (original) value[@"originalTransactionId"] = original;
    return value;
}

- (NSArray *)transactions {
    NSMutableArray *items = [NSMutableArray array];
    for (SKPaymentTransaction *tx in self.queue.transactions) {
        if (tx.transactionState == SKPaymentTransactionStatePurchasing ||
            tx.transactionState == SKPaymentTransactionStateFailed) continue;
        NSDictionary *item = [self transaction:tx];
        if (!item) return nil;
        [items addObject:item];
    }
    return items;
}

- (NSString *)purchaseError:(NSString *)identifier {
    if (!storeForeground()) return @"foreground_required";
    if (![SKPaymentQueue canMakePayments]) return @"payments_disabled";
    if ([self.submittedIDs containsObject:identifier] || self.restoring) return @"reconcile_first";
    for (SKPaymentTransaction *tx in self.queue.transactions) {
        if ([tx.payment.productIdentifier isEqual:identifier]) return @"reconcile_first";
    }
    return nil;
}

- (void)call:(NSString *)op args:(NSDictionary *)args done:(SurfaceCompletion)done {
    if (self.completion) { done(nil, @"busy"); return; }
    if ([op isEqual:@"reconcile"]) {
        NSArray *rows = [self transactions];
        done(rows, rows ? nil : @"invalid_transaction");
        return;
    }
    if ([op isEqual:@"finish"]) {
        if (!storeToken(args[@"token"])) { done(nil, @"invalid_token"); return; }
        for (SKPaymentTransaction *tx in self.queue.transactions) {
            if ((tx.transactionState == SKPaymentTransactionStatePurchased ||
                 tx.transactionState == SKPaymentTransactionStateRestored) &&
                [tx.transactionIdentifier isEqual:args[@"token"]]) {
                if (![self transaction:tx]) { done(nil, @"invalid_transaction"); return; }
                @try { [self.queue finishTransaction:tx]; }
                @catch (NSException *exception) { done(nil, @"finish_failed"); return; }
                [self.submittedIDs removeObject:tx.payment.productIdentifier];
                done(@YES, nil);
                return;
            }
        }
        done(nil, @"transaction_unavailable");
        return;
    }
    BOOL restore = [op isEqual:@"restore"];
    BOOL buy = [op isEqual:@"buy"];
    if (!restore && !buy && ![op isEqual:@"product"]) { done(nil, @"unknown_operation"); return; }
    NSString *identifier = args[@"id"];
    BOOL subscription = [args[@"type"] isEqual:@"subs"];
    if (!restore && (!storeProduct(identifier) || (!subscription && ![args[@"type"] isEqual:@"inapp"]))) {
        done(nil, @"invalid_product"); return;
    }
    if (buy) {
        if (args[@"offerToken"]) { done(nil, @"unsupported_offer"); return; }
        NSString *error = [self purchaseError:identifier];
        if (error) { done(nil, error); return; }
    }
    if (restore && !storeForeground()) { done(nil, @"foreground_required"); return; }
    if (restore && self.restoring) { done(nil, @"reconcile_first"); return; }

    self.completion = done;
    self.operation = op;
    self.subscription = subscription;
    self.productID = restore ? nil : identifier;
    NSUInteger generation = ++self.generation;
    __weak SurfacePurchases *owner = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 270 * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
        SurfacePurchases *current = owner;
        if (current.generation == generation) [current resolve:nil error:@"timeout"];
    });
    @try {
        if (restore) {
            self.restoring = YES;
            [self.queue restoreCompletedTransactions];
        } else {
            self.lookup = [[SKProductsRequest alloc] initWithProductIdentifiers:[NSSet setWithObject:identifier]];
            if (!self.lookup) { [self resolve:nil error:@"lookup_failed"]; return; }
            self.lookup.delegate = self;
            [self.lookup start];
        }
    } @catch (NSException *exception) {
        if (restore) self.restoring = NO;
        [self resolve:nil error:restore ? @"restore_failed" : @"lookup_failed"];
    }
}

- (void)request:(SKRequest *)request didFailWithError:(NSError *)error {
    dispatch_async(dispatch_get_main_queue(), ^{
        if (request && request == self.lookup) [self resolve:nil error:@"lookup_failed"];
    });
}

- (void)productsRequest:(SKProductsRequest *)request didReceiveResponse:(SKProductsResponse *)response {
    dispatch_async(dispatch_get_main_queue(), ^{
        if (!request || request != self.lookup) return;
        @try {
            self.lookup = nil;
            request.delegate = nil;
            SKProduct *item = response.products.firstObject;
            SKProductSubscriptionPeriod *period = item.subscriptionPeriod;
            if (response.products.count != 1 || ![item.productIdentifier isEqual:self.productID] ||
                (period != nil) != self.subscription || (period && (!period.numberOfUnits || period.unit > 3)) ||
                !item.price || !item.priceLocale.currencyCode.length) {
                [self resolve:nil error:@"product_unavailable"]; return;
            }
            if ([self.operation isEqual:@"buy"]) {
                // The queue, permission or foreground state may have changed during lookup.
                NSString *error = [self purchaseError:self.productID];
                if (error) { [self resolve:nil error:error]; return; }
                SKPayment *payment = [SKPayment paymentWithProduct:item];
                if (!payment) { [self resolve:nil error:@"payment_failed"]; return; }
                self.buying = YES;
                [self.submittedIDs addObject:self.productID];
                [self.queue addPayment:payment];
                return;
            }
            NSNumberFormatter *format = [NSNumberFormatter new];
            format.numberStyle = NSNumberFormatterCurrencyStyle;
            format.locale = item.priceLocale;
            NSMutableDictionary *offer = [@{@"price":[format stringFromNumber:item.price] ?: item.price.stringValue,
                                            @"currency":item.priceLocale.currencyCode} mutableCopy];
            if (period) {
                NSArray *units = @[@"D", @"W", @"M", @"Y"];
                offer[@"period"] = [NSString stringWithFormat:@"P%lu%@", (unsigned long)period.numberOfUnits,
                                     units[period.unit]];
            }
            [self resolve:@{@"id":item.productIdentifier, @"title":item.localizedTitle ?: @"",
                            @"description":item.localizedDescription ?: @"", @"offers":@[offer]} error:nil];
        } @catch (NSException *exception) {
            if (self.buying) [self.submittedIDs removeObject:self.productID];
            [self resolve:nil error:self.buying ? @"payment_failed" : @"lookup_failed"];
        }
    });
}

- (void)paymentQueue:(SKPaymentQueue *)queue updatedTransactions:(NSArray<SKPaymentTransaction *> *)transactions {
    NSArray *updates = [transactions copy];
    dispatch_async(dispatch_get_main_queue(), ^{
        if (!queue || queue != self.queue) return;
        for (SKPaymentTransaction *tx in updates) {
            // Ignore repeated or delayed callbacks for transactions that already left the queue.
            if ([queue.transactions indexOfObjectIdenticalTo:tx] == NSNotFound) continue;
            NSString *product = tx.payment.productIdentifier;
            BOOL matches = self.buying && [product isEqual:self.productID];
            if (tx.transactionState == SKPaymentTransactionStateFailed) {
                if (product) [self.submittedIDs removeObject:product];
                BOOL cancelled = storeCancelled(tx.error);
                @try { [queue finishTransaction:tx]; }
                @catch (NSException *exception) {
                    if (matches) [self resolve:nil error:@"finish_failed"];
                    continue;
                }
                if (matches) [self resolve:nil error:cancelled ? @"cancelled" : @"payment_failed"];
            } else if (tx.transactionState == SKPaymentTransactionStatePurchased ||
                       tx.transactionState == SKPaymentTransactionStateDeferred) {
                if (product) [self.submittedIDs removeObject:product];
                if (!matches) continue;
                NSDictionary *row = [self transaction:tx];
                [self resolve:row error:row ? nil : @"invalid_transaction"];
            }
        }
    });
}

- (void)restoreEnded:(SKPaymentQueue *)queue error:(NSString *)error {
    dispatch_async(dispatch_get_main_queue(), ^{
        if (!queue || queue != self.queue || !self.restoring) return;
        self.restoring = NO;
        if (![self.operation isEqual:@"restore"]) return;
        NSArray *rows = error ? nil : [self transactions];
        [self resolve:rows error:error ?: (rows ? nil : @"invalid_transaction")];
    });
}

- (void)paymentQueueRestoreCompletedTransactionsFinished:(SKPaymentQueue *)queue {
    [self restoreEnded:queue error:nil];
}

- (void)paymentQueue:(SKPaymentQueue *)queue restoreCompletedTransactionsFailedWithError:(NSError *)error {
    [self restoreEnded:queue error:storeCancelled(error) ? @"cancelled" : @"restore_failed"];
}
@end

static void storeRequest(NSString *op, NSDictionary *args, SurfaceCompletion done) {
    @try {
        if (!purchaseStore) purchaseStore = [SurfacePurchases new];
        if (!purchaseStore) { done(nil, @"billing_unavailable"); return; }
        [purchaseStore call:op args:args done:done];
    } @catch (NSException *exception) {
        if (purchaseStore.completion) [purchaseStore resolve:nil error:@"billing_unavailable"];
        else done(nil, @"billing_unavailable");
    }
}
