//
//  IntegrityPlugin.swift — lecodes-plugins/integrity
//
//  The "integrity" service. A plugin and not part of the SDK so that only the apps that install it
//  link DeviceCheck — and so that a host decides whether the app it runs may sign at all: the
//  LeCodes viewer links this module for its own key (IntegrityKey) and does not register the
//  service.
//

import Foundation
import LeCodes

public enum LeCodesIntegrityPlugin {

    public static let pluginId = "integrity"

    public static func register(in engine: LeCodesEngine) {
        IntegrityChannel.register(in: engine) { _, _ in IntegrityService() }
    }
}
