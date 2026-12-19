// The UI may be waiting for PHP. Never wait for the main queue from a plugin.
static NSMutableDictionary<NSString *, id> *requests;

static void finish_request(NSString *token, NSDictionary *result) {
    @synchronized (requests) {
        if (requests[token] != NSNull.null) return;
        requests[token] = [result[@"ok"] boolValue]
            ? success(@{@"done": @YES, @"value": result[@"value"]}) : result;
    }
}

static NSDictionary *poll_request(NSDictionary *payload) {
    NSString *token = text(payload, @"request");
    @synchronized (requests) {
        if (!token.length || !requests[token]) return failure(@"Unknown native request.");
        id result = requests[token];
        if (result == NSNull.null) return success(@{@"done": @NO});
        [requests removeObjectForKey:token];
        return result;
    }
}

static NSDictionary *submit(NSString *op, NSDictionary *args, void (^start)(NSString *)) {
    static dispatch_once_t once;
    dispatch_once(&once, ^{ requests = [NSMutableDictionary dictionary]; });
    if ([op isEqual:@"poll"]) return poll_request(args);
    NSString *token = NSUUID.UUID.UUIDString;
    @synchronized (requests) {
        if (requests.count >= 128) return failure(@"busy");
        requests[token] = NSNull.null;
    }
    dispatch_async(dispatch_get_main_queue(), ^{
        @try { start(token); }
        @catch (NSException *exception) { finish_request(token, failure(@"Native operation failed")); }
    });
    return success(@{@"request":token});
}
