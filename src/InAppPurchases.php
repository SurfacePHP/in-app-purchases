<?php

declare(strict_types=1);

namespace Surface\InAppPurchases;

use InvalidArgumentException;
use Surface\Native;
use Surface\NativeRequest;

final class InAppPurchases
{
    private const PLUGIN = 'in_app_purchases';

    public static function product(string $id, bool $subscription = false): NativeRequest
    {
        return Native::request(self::PLUGIN, 'product', self::item($id, $subscription));
    }

    public static function buy(string $id, bool $subscription = false, ?string $offerToken = null): NativeRequest
    {
        $args = self::item($id, $subscription);
        if ($offerToken !== null) {
            $args['offerToken'] = self::token($offerToken);
        }
        return Native::request(self::PLUGIN, 'buy', $args);
    }

    /** User-initiated restore. On iOS this can trigger an App Store sign-in prompt. */
    public static function restore(): NativeRequest
    {
        return Native::request(self::PLUGIN, 'restore');
    }

    /** Reconcile Google Play ownership or recover unfinished StoreKit transactions. */
    public static function reconcile(): NativeRequest
    {
        return Native::request(self::PLUGIN, 'reconcile');
    }

    /** Only after server verification and durable fulfillment. */
    public static function finish(string $token, bool $consumable = false): NativeRequest
    {
        return Native::request(self::PLUGIN, 'finish', [
            'token' => self::token($token),
            'consumable' => $consumable,
        ]);
    }

    private static function item(string $id, bool $subscription): array
    {
        if (!preg_match('/\A[A-Za-z0-9_.-]{1,255}\z/', $id)) {
            throw new InvalidArgumentException('Invalid store product ID.');
        }
        return ['id' => $id, 'type' => $subscription ? 'subs' : 'inapp'];
    }

    private static function token(string $token): string
    {
        if (!preg_match('/\A[!-~]{1,8192}\z/', $token)) {
            throw new InvalidArgumentException('Invalid store token.');
        }
        return $token;
    }
}
