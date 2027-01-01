#import "SurfaceApplePlugin.h"
#if TARGET_OS_IOS
#include "../apple-store.h"
#endif

SURFACE_APPLE_PLUGIN(in_app_purchases, ^(NSString *op, NSDictionary *args, SurfaceCompletion done) {
#if TARGET_OS_IOS
    storeRequest(op, args, done);
#else
    done(nil, @"unsupported_platform");
#endif
})
