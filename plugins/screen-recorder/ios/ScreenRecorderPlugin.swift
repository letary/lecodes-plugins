//
//  ScreenRecorderPlugin.swift — lecodes-plugins/screen-recorder
//
//  The "screenRecorder" service: a video of the app's own screen, with its sound, to an .mp4
//  (ReplayKit). The contract has no permission: the system asks the user itself, at `start`.
//

import Foundation
import LeCodes

public enum LeCodesScreenRecorderPlugin {

    public static let pluginId = "screen-recorder"

    public static func register(in engine: LeCodesEngine) {
        ScreenRecorderChannel.register(in: engine) { _, events in ScreenRecorderService(events) }
    }
}
