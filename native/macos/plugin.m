#import <AppKit/AppKit.h>
#define PLUGIN_ID "in_app_purchases"
#include "abi.h"
#include "requests.h"
typedef void (^SurfaceCompletion)(id, NSString *);
#include "../apple-store.h"

__attribute__((visibility("default"))) void surface_plugin_shutdown(void) {
    if (NSThread.isMainThread) [purchaseStore stop:nil];
    else dispatch_async(dispatch_get_main_queue(), ^{ [purchaseStore stop:nil]; });
}

static NSDictionary *dispatch(NSString *operation, NSDictionary *payload) {
    return submit(operation, payload, ^(NSString *token) {
        storeRequest(operation, payload, ^(id value, NSString *error) {
            finish_request(token, error ? failure(error) : success(value));
        });
    });
}
