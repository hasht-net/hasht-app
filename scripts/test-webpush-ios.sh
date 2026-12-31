#!/bin/sh
# Runs the RFC 8291 test vector against the Swift decryptor the iOS
# Notification Service Extension uses.
set -e
cd "$(dirname "$0")/.."
out="$(mktemp -d)"
swiftc -o "$out/webpush-test" ios/App/Shared/WebPush.swift ios/App/Shared/ShareSession.swift ios/App/Shared/PushReadState.swift scripts/webpush-test/main.swift
"$out/webpush-test"
swiftc -o "$out/push-read-test" ios/App/Shared/PushReadState.swift scripts/push-read-test/main.swift
"$out/push-read-test"
swiftc -o "$out/notification-delivery-test" ios/App/Shared/NotificationDelivery.swift ios/App/Shared/PushTransport.swift scripts/notification-delivery-test/main.swift
"$out/notification-delivery-test"
