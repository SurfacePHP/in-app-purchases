<?php

declare(strict_types=1);

use Surface\NativePluginException;
use Surface\NativeRequest;
use Surface\InAppPurchases\InAppPurchases;

require ($argv[1] ?? dirname(__DIR__) . '/vendor/autoload.php');
require_once dirname(__DIR__) . '/src/InAppPurchases.php';

function check(bool $condition, string $message): void
{
    if (!$condition) {
        throw new LogicException($message);
    }
}

function surface_native_call(string $plugin, string $operation, string $payload): string
{
    global $calls, $response;
    check($plugin === 'in_app_purchases', 'Unexpected native plugin');
    $args = json_decode($payload, true, flags: JSON_THROW_ON_ERROR);
    if ($operation === 'poll') {
        check($args === ['request' => 'test'], 'Wrong request handle');
        return json_encode(is_string($response)
            ? ['ok' => false, 'error' => $response]
            : ['ok' => true, 'value' => ['done' => true, 'value' => $response]], JSON_THROW_ON_ERROR);
    }
    $calls[] = [$operation, $args];
    return '{"ok":true,"value":{"request":"test"}}';
}

function resolve(NativeRequest $request, mixed $expected): void
{
    global $response;
    $response = $expected;
    $actual = null;
    $request->then(
        function ($value) use (&$actual) { $actual = $value; },
        function (NativePluginException $error) use (&$actual) { $actual = $error->reason; },
    );
    check(NativeRequest::tick() && $actual === $expected, 'Unexpected response');
}

$calls = [];
foreach ([
    fn() => InAppPurchases::product(''),
    fn() => InAppPurchases::buy('bad id'),
    fn() => InAppPurchases::buy('coins', offerToken: ''),
    fn() => InAppPurchases::finish("bad\ntoken"),
    fn() => InAppPurchases::finish(str_repeat('t', 8193)),
] as $invalid) {
    try {
        $invalid();
        throw new LogicException('Invalid input accepted');
    } catch (InvalidArgumentException) {
    }
}
$transaction = ['store' => 'google', 'products' => ['pro'], 'token' => 'order', 'state' => 'purchased'];
resolve(InAppPurchases::product('pro', true), ['id' => 'pro', 'offers' => [['offerToken' => 'monthly']]]);
resolve(InAppPurchases::buy('pro', true, 'monthly'), ['state' => 'pending']);
resolve(InAppPurchases::buy('coins'), 'cancelled');
resolve(InAppPurchases::reconcile(), [$transaction]);
resolve(InAppPurchases::restore(), []);
check($calls === [
    ['product', ['id' => 'pro', 'type' => 'subs']],
    ['buy', ['id' => 'pro', 'type' => 'subs', 'offerToken' => 'monthly']],
    ['buy', ['id' => 'coins', 'type' => 'inapp']],
    ['reconcile', []],
    ['restore', []],
], 'Unexpected operation or automatic fulfillment');
resolve(InAppPurchases::finish('order'), true);
resolve(InAppPurchases::finish('consumable-order', true), true);
check(array_slice($calls, -2) === [
    ['finish', ['token' => 'order', 'consumable' => false]],
    ['finish', ['token' => 'consumable-order', 'consumable' => true]],
], 'Incorrect finish mode');
echo "InAppPurchases PHP contract passed\n";
