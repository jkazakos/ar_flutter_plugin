import ARCoreCloudAnchors
import ARCoreGeospatial
import ARKit
import Combine
import Flutter
import Foundation
import UIKit

class IosARView: NSObject, FlutterPlatformView, ARSCNViewDelegate, UIGestureRecognizerDelegate,
    ARSessionDelegate
{
    let sceneView: ARSCNView
    let coachingView: ARCoachingOverlayView
    let sessionManagerChannel: FlutterMethodChannel
    let objectManagerChannel: FlutterMethodChannel
    let anchorManagerChannel: FlutterMethodChannel
    var showPlanes = false
    var customPlaneTexturePath: String? = nil
    private var trackedPlanes = [UUID: (SCNNode, SCNNode)]()
    let modelBuilder = ArModelBuilder()

    var cancellableCollection = Set<AnyCancellable>()  //Used to store all cancellables in (needed for working with Futures)
    var anchorCollection = [String: ARAnchor]()  //Used to bookkeep all anchors created by Flutter calls

    // A node waiting for ARKit to create the node of its anchor
    private struct PendingNode {
        let anchorIdentifier: UUID
        let node: SCNNode
        let completion: (Bool) -> Void
    }
    private var pendingNodes = [PendingNode]()  // Only used on the main thread

    private var cloudAnchorHandler: CloudAnchorHandler? = nil
    private var arcoreSession: GARSession? = nil
    private var arcoreMode: Bool = false
    private var latestGarFrame: GARFrame? = nil
    private var configuration: ARWorldTrackingConfiguration!
    private var tappedPlaneAnchorAlignment = ARPlaneAnchor.Alignment.horizontal  // default alignment

    private var panStartLocation: CGPoint?
    private var panCurrentLocation: CGPoint?
    private var panCurrentVelocity: CGPoint?
    private var panCurrentTranslation: CGPoint?
    private var rotationStartLocation: CGPoint?
    private var rotation: CGFloat?
    private var rotationVelocity: CGFloat?
    private var panningNode: SCNNode?
    private var panningNodeCurrentWorldLocation: SCNVector3?

    init(
        frame: CGRect,
        viewIdentifier viewId: Int64,
        arguments args: Any?,
        binaryMessenger messenger: FlutterBinaryMessenger
    ) {
        self.sceneView = ARSCNView(frame: frame)
        self.coachingView = ARCoachingOverlayView(frame: frame)

        self.sessionManagerChannel = FlutterMethodChannel(
            name: "arsession_\(viewId)", binaryMessenger: messenger)
        self.objectManagerChannel = FlutterMethodChannel(
            name: "arobjects_\(viewId)", binaryMessenger: messenger)
        self.anchorManagerChannel = FlutterMethodChannel(
            name: "aranchors_\(viewId)", binaryMessenger: messenger)
        super.init()

        let configuration = ARWorldTrackingConfiguration()  // Create default configuration before initializeARView is called
        self.sceneView.delegate = self
        self.coachingView.delegate = self
        self.sceneView.session.run(configuration)
        self.sceneView.session.delegate = self

        // The messenger keeps these handlers, so with a strong reference this view would never be released
        self.sessionManagerChannel.setMethodCallHandler { [weak self] call, result in
            self?.onSessionMethodCalled(call, result)
        }
        self.objectManagerChannel.setMethodCallHandler { [weak self] call, result in
            self?.onObjectMethodCalled(call, result)
        }
        self.anchorManagerChannel.setMethodCallHandler { [weak self] call, result in
            self?.onAnchorMethodCalled(call, result)
        }
    }

    // Flutter doesn't tell iOS views that they were closed, it only releases them
    deinit {
        // The last reference can be gone on the rendering thread, but Flutter only allows channel changes on the main thread
        DispatchQueue.main.async {
            [sceneView, sessionManagerChannel, objectManagerChannel, anchorManagerChannel] in
            sceneView.session.pause()
            sessionManagerChannel.setMethodCallHandler(nil)
            objectManagerChannel.setMethodCallHandler(nil)
            anchorManagerChannel.setMethodCallHandler(nil)
        }
    }

    func view() -> UIView {
        return self.sceneView
    }

    func onDispose(_ result: FlutterResult) {
        sceneView.session.pause()
        resolvePendingNodes(where: { _ in true }, attachTo: nil)
        self.sessionManagerChannel.setMethodCallHandler(nil)
        self.objectManagerChannel.setMethodCallHandler(nil)
        self.anchorManagerChannel.setMethodCallHandler(nil)
        result(nil)
    }

    func onSessionMethodCalled(_ call: FlutterMethodCall, _ result: @escaping FlutterResult) {
        let arguments = call.arguments as? [String: Any]

        switch call.method {
        case "init":
            //self.sessionManagerChannel.invokeMethod("onError", arguments: ["SessionTEST from iOS"])
            //result(nil)
            initializeARView(arguments: arguments!, result: result)
            break
        case "placeBasedOnCoordinates":
            let coordinates = CGPoint(
                x: CGFloat(arguments!["x"] as! Float), y: CGFloat(arguments!["y"] as! Float))
            let htResult = parseTouchLocation(touchLocation: coordinates, returnHitResult: true)
            result(htResult)
            break
        case "checkEarthTracking":
            if let earth = latestGarFrame?.earth {
                let trackingStateStr: String
                switch earth.trackingState {
                case .tracking: trackingStateStr = "TRACKING"
                case .paused: trackingStateStr = "PAUSED"
                case .stopped: trackingStateStr = "STOPPED"
                @unknown default: trackingStateStr = "UNKNOWN"
                }

                let earthStateStr: String
                switch earth.earthState {
                case .enabled: earthStateStr = "ENABLED"
                case .errorInternal: earthStateStr = "ERROR_INTERNAL"
                case .errorNotAuthorized: earthStateStr = "ERROR_NOT_AUTHORIZED"
                case .errorResourceExhausted: earthStateStr = "ERROR_RESOURCE_EXHAUSTED"
                @unknown default: earthStateStr = "UNKNOWN"
                }

                var resultMap = [String: String]()
                resultMap["trackingState"] = trackingStateStr
                resultMap["earthState"] = earthStateStr
                result(resultMap)
            } else {
                var resultMap = [String: String]()
                resultMap["trackingState"] = "ERROR"
                resultMap["earthState"] = "ERROR_EARTH_NOT_AVAILABLE"
                result(resultMap)
            }
            break
        case "getCameraPose":
            if let cameraPose = sceneView.session.currentFrame?.camera.transform {
                result(serializeMatrix(cameraPose))
            } else {
                result(FlutterError())
            }
            break
        case "getAnchorPose":
            if let cameraPose = anchorCollection[arguments?["anchorId"] as! String]?.transform {
                result(serializeMatrix(cameraPose))
            } else {
                result(FlutterError())
            }
            break
        case "setNodeLookDirection":
            if let anchorId = arguments!["anchorId"] as? String,
                let dir = arguments!["lookDirection"] as? [Double]
            {
                if dir.count >= 3, let anchor = anchorCollection[anchorId] {
                    if let anchorNode = sceneView.node(for: anchor) {
                        if let childNode = anchorNode.childNodes.first {
                            let direction = SCNVector3(Float(dir[0]), Float(dir[1]), Float(dir[2]))
                            // Calculate look at position
                            let lookAtPosition = SCNVector3(
                                childNode.worldPosition.x + direction.x,
                                childNode.worldPosition.y + direction.y,
                                childNode.worldPosition.z + direction.z)
                            childNode.look(at: lookAtPosition)
                            result(nil)
                        } else {
                            result(
                                FlutterError(
                                    code: "Error", message: "Could not apply rotation", details: nil
                                ))
                        }
                    } else {
                        result(
                            FlutterError(
                                code: "Error",
                                message: "AnchorNode not found for anchorId: \(anchorId)",
                                details: nil))
                    }
                } else {
                    result(
                        FlutterError(
                            code: "Error", message: "Invalid arguments for setNodeLookDirection",
                            details: nil))
                }
            } else {
                result(
                    FlutterError(
                        code: "Error", message: "Invalid arguments for setNodeLookDirection",
                        details: nil))
            }
            break
        case "snapshot":
            // call the SCNView Snapshot method and return the Image
            let snapshotImage = sceneView.snapshot()
            // Encoding the image takes too long for the main thread
            DispatchQueue.global(qos: .userInitiated).async {
                let bytes = snapshotImage.pngData()
                DispatchQueue.main.async {
                    if let bytes = bytes {
                        result(FlutterStandardTypedData(bytes: bytes))
                    } else {
                        result(nil)
                    }
                }
            }
        case "dispose":
            onDispose(result)
            break
        default:
            result(FlutterMethodNotImplemented)
            break
        }
    }

    func onObjectMethodCalled(_ call: FlutterMethodCall, _ result: @escaping FlutterResult) {
        let arguments = call.arguments as? [String: Any]

        switch call.method {
        case "init":
            self.objectManagerChannel.invokeMethod("onError", arguments: ["ObjectTEST from iOS"])
            result(nil)
            break
        case "addNode":
            addNode(dict_node: arguments!).sink(
                receiveCompletion: { completion in },
                receiveValue: { val in
                    result(val)
                }
            ).store(in: &self.cancellableCollection)
            break
        case "addNodeToPlaneAnchor":
            if let dict_node = arguments!["node"] as? [String: Any],
                let dict_anchor = arguments!["anchor"] as? [String: Any]
            {
                addNode(dict_node: dict_node, dict_anchor: dict_anchor).sink(
                    receiveCompletion: { completion in },
                    receiveValue: { val in
                        result(val)
                    }
                ).store(in: &self.cancellableCollection)
            } else {
                result(false)
            }
            break
        case "addNodeToGeospatialAnchor":
            if let dict_node = arguments!["node"] as? [String: Any],
                let dict_anchor = arguments!["anchor"] as? [String: Any]
            {
                addNode(dict_node: dict_node, dict_anchor: dict_anchor).sink(
                    receiveCompletion: { completion in },
                    receiveValue: { val in
                        result(val)
                    }
                ).store(in: &self.cancellableCollection)
            } else {
                result(false)
            }
            break
        case "preloadModel":
            // Types 0 and 4 are the models in the Flutter assets folder
            if let uri = arguments?["uri"] as? String, let type = arguments?["type"] as? Int,
                type == 0 || type == 4
            {
                result(
                    modelBuilder.preloadAssetModel(
                        modelPath: FlutterDartProject.lookupKey(forAsset: uri)))
            } else {
                result(false)
            }
            break
        case "removeNode":
            if let name = arguments!["name"] as? String {
                resolvePendingNodes(where: { $0.node.name == name }, attachTo: nil)
                sceneView.scene.rootNode.childNode(withName: name, recursively: true)?
                    .removeFromParentNode()
            }
            result(nil)
            break
        case "transformationChanged":
            if let name = arguments!["name"] as? String,
                let transform = arguments!["transformation"] as? [NSNumber]
            {
                transformNode(name: name, transform: transform)
            }
            result(nil)
            break
        default:
            result(FlutterMethodNotImplemented)
            break
        }
    }

    func onAnchorMethodCalled(_ call: FlutterMethodCall, _ result: @escaping FlutterResult) {
        let arguments = call.arguments as? [String: Any]

        switch call.method {
        case "init":
            self.objectManagerChannel.invokeMethod("onError", arguments: ["ObjectTEST from iOS"])
            result(nil)
            break
        case "addAnchor":
            if let type = arguments!["type"] as? Int {
                switch type {
                case 0:  //Plane Anchor
                    if let transform = arguments!["transformation"] as? [NSNumber],
                        let name = arguments!["name"] as? String
                    {
                        addPlaneAnchor(transform: transform, name: name)
                        result(true)
                    } else {
                        result(false)
                    }
                    break
                case 1:  //Geospatial Anchor
                    print("GeoAnchor: addAnchor called for Geospatial Anchor")
                    if let lat = arguments!["latitude"] as? Double,
                        let lon = arguments!["longitude"] as? Double,
                        let alt = arguments!["altitude"] as? Double,
                        let name = arguments!["name"] as? String,
                        let qx = arguments!["qx"] as? Double,
                        let qy = arguments!["qy"] as? Double,
                        let qz = arguments!["qz"] as? Double,
                        let qw = arguments!["qw"] as? Double
                    {

                        print(
                            "GeoAnchor: Received arguments: lat=\(lat), lon=\(lon), alt=\(alt), name=\(name), qx=\(qx), qy=\(qy), qz=\(qz), qw=\(qw)"
                        )

                        guard let arcoreSession = self.arcoreSession else {
                            self.sessionManagerChannel.invokeMethod(
                                "onError",
                                arguments: ["iOS GeoAnchor: ARCore session not initialized"])
                            result(
                                FlutterError(
                                    code: "Error", message: "ARCore session not initialized",
                                    details: nil))
                            return
                        }

                        guard let earth = latestGarFrame?.earth else {
                            self.sessionManagerChannel.invokeMethod(
                                "onError", arguments: ["iOS GeoAnchor: ARCore Earth not available"])
                            result(
                                FlutterError(
                                    code: "Error", message: "ARCore Earth not available",
                                    details: nil))
                            return
                        }

                        if earth.trackingState != .tracking {
                            result(
                                FlutterError(
                                    code: "EARTH_NOT_TRACKING", message: "Earth not tracking.",
                                    details: nil))
                            return
                        }

                        if let cameraPose = earth.cameraGeospatialTransform {
                            print("GeoAnchor: Camera WGS84 Altitude: \(cameraPose.altitude)")
                            print("GeoAnchor: Requested Anchor Altitude: \(alt)")
                            print("GeoAnchor: Altitude Difference: \(alt - cameraPose.altitude)")
                        }

                        do {
                            var coordinates = CLLocationCoordinate2D()
                            coordinates.latitude = lat
                            coordinates.longitude = lon

                            let ganchor = try arcoreSession.createAnchor(
                                coordinate: coordinates,
                                altitude: alt,
                                eastUpSouthQAnchor: simd_quatf(
                                    ix: Float(qx), iy: Float(qy), iz: Float(qz), r: Float(qw))
                            )

                            let newAnchor = ARAnchor(transform: ganchor.transform)
                            self.sceneView.session.add(anchor: newAnchor)
                            self.anchorCollection[name] = newAnchor

                            print("GeoAnchor: ✅ Node placed and stored with name: \(name)")

                            let serialized = serializeGeospatialAnchor(
                                anchor: newAnchor,
                                anchorNode: nil,
                                ganchor: ganchor,
                                name: name,
                                latitude: lat,
                                longitude: lon,
                                altitude: alt,
                                qx: Float(qx),
                                qy: Float(qy),
                                qz: Float(qz),
                                qw: Float(qw)
                            )
                            print("GeoAnchor: Sending serialized anchor data")
                            result(serialized)
                            print("GeoAnchor: addAnchor exited successfully for Geospatial Anchor.")

                        } catch {
                            self.sessionManagerChannel.invokeMethod(
                                "onError",
                                arguments: [
                                    "iOS GeoAnchor: Failed to create anchor. \(error.localizedDescription)"
                                ])
                            result(
                                FlutterError(
                                    code: "Error", message: "Failed to create geospatial anchor.",
                                    details: nil))
                        }
                    } else {
                        print("GeoAnchor: Missing lat, long, alt, name or quaternion arguments.")
                        result(
                            FlutterError(
                                code: "Error", message: "Missing arguments for geospatial anchor.",
                                details: nil))
                    }
                    break
                default:
                    result(false)

                }
            } else {
                result(nil)
            }
            break
        case "removeAnchor":
            if let name = arguments!["name"] as? String {
                deleteAnchor(anchorName: name)
            }
            result(nil)
            break
        case "initGeospatialMode":
            var apiKey: String? = nil
            let envKey = FlutterDartProject.lookupKey(forAsset: ".env")
            if let envPath = Bundle.main.path(forResource: envKey, ofType: nil),
                let envString = try? String(contentsOfFile: envPath)
            {
                envString.enumerateLines { line, _ in
                    let parts = line.split(separator: "=", maxSplits: 1).map(String.init)
                    if parts.count == 2,
                        parts[0].trimmingCharacters(in: .whitespaces) == "GOOGLE_MAPS_KEY"
                    {
                        var key = parts[1].trimmingCharacters(
                            in: CharacterSet(charactersIn: " \"'"))
                        apiKey = key.trimmingCharacters(in: .whitespacesAndNewlines)
                    }
                }
            }

            if let key = apiKey {
                do {
                    arcoreSession = try GARSession(apiKey: key, bundleIdentifier: nil)
                    arcoreSession!.delegateQueue = DispatchQueue.main

                    let configuration = GARSessionConfiguration()
                    configuration.geospatialMode = .enabled
                    arcoreSession?.setConfiguration(configuration, error: nil)

                    // Apple ARKit config requires gravityAndHeading for Geospatial
                    if self.configuration == nil {
                        self.configuration = ARWorldTrackingConfiguration()
                        self.configuration.environmentTexturing = .automatic
                    }
                    self.configuration.worldAlignment = .gravityAndHeading
                    self.sceneView.session.run(self.configuration, options: [])

                    arcoreMode = true
                    result(nil)
                } catch {
                    sessionManagerChannel.invokeMethod(
                        "onError",
                        arguments: [
                            "Error initializing Google AR Session with API key: \(error.localizedDescription)"
                        ])
                    result(
                        FlutterError(
                            code: "Error", message: "Failed to initialize ARCore with API Key",
                            details: nil))
                }
            } else {
                sessionManagerChannel.invokeMethod(
                    "onError",
                    arguments: ["Error finding GOOGLE_MAPS_KEY in .env for Geospatial API."])
                result(FlutterError(code: "Error", message: "API key not found", details: nil))
            }
            break
        case "initGoogleCloudAnchorMode":
            arcoreSession = try! GARSession.session()

            if arcoreSession != nil {

                //                    configuration.cloudAnchorMode = .enabled;

                if let token = JWTGenerator().generateWebToken() {
                    arcoreSession!.setAuthToken(token)

                    cloudAnchorHandler = CloudAnchorHandler(session: arcoreSession!)
                    arcoreSession!.delegate = cloudAnchorHandler
                    arcoreSession!.delegateQueue = DispatchQueue.main

                    let configuration = GARSessionConfiguration()
                    configuration.cloudAnchorMode = .enabled
                    arcoreSession?.setConfiguration(configuration, error: nil)

                    arcoreMode = true
                } else {
                    sessionManagerChannel.invokeMethod(
                        "onError",
                        arguments: [
                            "Error generating JWT, have you added cloudAnchorKey.json into the example/ios/Runner directory?"
                        ])
                }
            } else {
                sessionManagerChannel.invokeMethod(
                    "onError", arguments: ["Error initializing Google AR Session"])
            }
            result(nil)
            break
        case "uploadAnchor":
            if let anchorName = arguments!["name"] as? String,
                let anchor = anchorCollection[anchorName]
            {
                print("---------------- HOSTING INITIATED ------------------")
                if let ttl = arguments!["ttl"] as? Int {
                    cloudAnchorHandler?.hostCloudAnchorWithTtl(
                        anchorName: anchorName, anchor: anchor,
                        listener: cloudAnchorUploadedListener(parent: self), ttl: ttl)
                } else {
                    cloudAnchorHandler?.hostCloudAnchor(
                        anchorName: anchorName, anchor: anchor,
                        listener: cloudAnchorUploadedListener(parent: self))
                }
                result(true)
            } else {
                result(false)
            }
            break
        case "downloadAnchor":
            if let anchorId = arguments!["cloudanchorid"] as? String,
                let cloudAnchorHandler = cloudAnchorHandler
            {
                print("---------------- RESOLVING INITIATED ------------------")
                cloudAnchorHandler.resolveCloudAnchor(
                    anchorId: anchorId,
                    listener: cloudAnchorDownloadedListener(parent: self, result: result))
            } else {
                result(false)
            }
            break
        default:
            result(FlutterMethodNotImplemented)
            break
        }
    }

    func initializeARView(arguments: [String: Any], result: FlutterResult) {
        // Set plane detection configuration
        self.configuration = ARWorldTrackingConfiguration()
        self.configuration.environmentTexturing = .automatic
        if let planeDetectionConfig = arguments["planeDetectionConfig"] as? Int {
            switch planeDetectionConfig {
            case 1:
                configuration.planeDetection = .horizontal

            case 2:
                if #available(iOS 11.3, *) {
                    configuration.planeDetection = .vertical
                }
            case 3:
                if #available(iOS 11.3, *) {
                    configuration.planeDetection = [.horizontal, .vertical]
                }
            default:
                configuration.planeDetection = []
            }
        }

        // Set plane rendering options
        if let configShowPlanes = arguments["showPlanes"] as? Bool {
            showPlanes = configShowPlanes
            if showPlanes {
                // Visualize currently tracked planes
                for plane in trackedPlanes.values {
                    plane.0.addChildNode(plane.1)
                }
            } else {
                // Remove currently visualized planes
                for plane in trackedPlanes.values {
                    plane.1.removeFromParentNode()
                }
            }
        }
        if let configCustomPlaneTexturePath = arguments["customPlaneTexturePath"] as? String {
            customPlaneTexturePath = configCustomPlaneTexturePath
        }

        // Set debug options
        var debugOptions = ARSCNDebugOptions().rawValue
        if let showFeaturePoints = arguments["showFeaturePoints"] as? Bool {
            if showFeaturePoints {
                debugOptions |= ARSCNDebugOptions.showFeaturePoints.rawValue
            }
        }
        if let showWorldOrigin = arguments["showWorldOrigin"] as? Bool {
            if showWorldOrigin {
                debugOptions |= ARSCNDebugOptions.showWorldOrigin.rawValue
            }
        }
        self.sceneView.debugOptions = ARSCNDebugOptions(rawValue: debugOptions)

        if let configHandleTaps = arguments["handleTaps"] as? Bool {
            if configHandleTaps {
                let tapGestureRecognizer = UITapGestureRecognizer(
                    target: self, action: #selector(handleTap(_:)))
                tapGestureRecognizer.delegate = self
                self.sceneView.gestureRecognizers?.append(tapGestureRecognizer)
            }
        }

        if let configHandlePans = arguments["handlePans"] as? Bool {
            if configHandlePans {
                let panGestureRecognizer = UIPanGestureRecognizer(
                    target: self, action: #selector(handlePan(_:)))
                panGestureRecognizer.maximumNumberOfTouches = 1
                panGestureRecognizer.delegate = self
                self.sceneView.gestureRecognizers?.append(panGestureRecognizer)
            }
        }

        if let configHandleRotation = arguments["handleRotation"] as? Bool {
            if configHandleRotation {
                let rotationGestureRecognizer = UIRotationGestureRecognizer(
                    target: self, action: #selector(handleRotation(_:)))
                rotationGestureRecognizer.delegate = self
                self.sceneView.gestureRecognizers?.append(rotationGestureRecognizer)
            }
        }

        // Add coaching view
        if let configShowAnimatedGuide = arguments["showAnimatedGuide"] as? Bool {
            if configShowAnimatedGuide {
                if self.sceneView.superview != nil && self.coachingView.superview == nil {
                    self.sceneView.addSubview(self.coachingView)
                    //            self.coachingView.translatesAutoresizingMaskIntoConstraints = false
                    self.coachingView.autoresizingMask = [
                        .flexibleWidth, .flexibleHeight,
                    ]
                    self.coachingView.session = self.sceneView.session
                    self.coachingView.activatesAutomatically = true
                    if configuration.planeDetection == .horizontal {
                        self.coachingView.goal = .horizontalPlane
                    } else {
                        self.coachingView.goal = .verticalPlane
                    }
                    // TODO: look into constraints issue. This causes a crash:
                    /**
                     Terminating app due to uncaught exception 'NSGenericException', reason: 'Unable to activate constraint with anchors <NSLayoutXAxisAnchor:0x28342dec0 "ARCoachingOverlayView:0x13a470ae0.centerX"> and <NSLayoutXAxisAnchor:0x28342c680 "FlutterTouchInterceptingView:0x10bad1c90.centerX"> because they have no common ancestor.  Does the constraint or its anchors reference items in different view hierarchies?  That's illegal.'
                     */
                    //            NSLayoutConstraint.activate([
                    //                self.coachingView.centerXAnchor.constraint(equalTo: self.sceneView.superview!.centerXAnchor),
                    //                self.coachingView.centerYAnchor.constraint(equalTo: self.sceneView.superview!.centerYAnchor),
                    //                self.coachingView.widthAnchor.constraint(equalTo: self.sceneView.superview!.widthAnchor),
                    //                self.coachingView.heightAnchor.constraint(equalTo: self.sceneView.superview!.heightAnchor)
                    //                ])
                }
            }
        }

        // Update session configuration
        self.sceneView.session.run(configuration)
        result(nil)
    }

    func renderer(_ renderer: SCNSceneRenderer, didAdd node: SCNNode, for anchor: ARAnchor) {

        if let planeAnchor = anchor as? ARPlaneAnchor {
            let plane = modelBuilder.makePlane(
                anchor: planeAnchor, flutterAssetFile: customPlaneTexturePath)
            trackedPlanes[anchor.identifier] = (node, plane)
            if showPlanes {
                node.addChildNode(plane)
            }
        } else {
            // Called on the rendering thread
            DispatchQueue.main.async { [weak self] in
                self?.resolvePendingNodes(
                    where: { $0.anchorIdentifier == anchor.identifier }, attachTo: node)
            }
        }
    }

    func renderer(_ renderer: SCNSceneRenderer, didUpdate node: SCNNode, for anchor: ARAnchor) {

        if let planeAnchor = anchor as? ARPlaneAnchor, let plane = trackedPlanes[anchor.identifier]
        {
            modelBuilder.updatePlaneNode(planeNode: plane.1, anchor: planeAnchor)
        }
    }

    func renderer(_ renderer: SCNSceneRenderer, didRemove node: SCNNode, for anchor: ARAnchor) {
        trackedPlanes.removeValue(forKey: anchor.identifier)
    }

    func session(_ session: ARSession, didUpdate frame: ARFrame) {
        if arcoreMode {
            do {
                if let garFrame = try arcoreSession?.update(frame) {
                    self.latestGarFrame = garFrame
                }
            } catch {
                print(error)
            }
        }
    }

    // Attaches the matching pending nodes to [anchorNode], or drops them if it is nil
    private func resolvePendingNodes(
        where matches: (PendingNode) -> Bool, attachTo anchorNode: SCNNode?
    ) {
        let resolved = pendingNodes.filter(matches)
        pendingNodes.removeAll(where: matches)
        for pending in resolved {
            anchorNode?.addChildNode(pending.node)
            pending.completion(anchorNode != nil)
        }
    }

    func addNode(dict_node: [String: Any], dict_anchor: [String: Any]? = nil) -> Future<Bool, Never>
    {

        return Future { promise in

            let attachNodeToAnchorOrScene: (SCNNode) -> Void = { node in
                // anchorCollection is keyed by name, which hosted anchors keep after upload
                let targetName =
                    dict_anchor?["name"] as? String ?? dict_anchor?["cloudanchorid"] as? String
                if let targetName = targetName, dict_anchor?["type"] as? Int != nil {
                    if let anchor = self.anchorCollection[targetName] {
                        if let anchorNode = self.sceneView.node(for: anchor) {
                            // Attach node to the top-level node of the specified anchor
                            anchorNode.addChildNode(node)
                            promise(.success(true))
                        } else {
                            // ARKit creates the top-level node of a new anchor when it renders the next frame
                            self.pendingNodes.append(
                                PendingNode(
                                    anchorIdentifier: anchor.identifier, node: node,
                                    completion: { promise(.success($0)) }))
                        }
                    } else {
                        promise(.success(false))
                    }
                } else {
                    // Attach to top-level node of the scene
                    self.sceneView.scene.rootNode.addChildNode(node)
                    promise(.success(true))
                }
            }

            switch dict_node["type"] as! Int {
            case 0, 4:  // GLTF2 or GLB Model from Flutter asset folder
                // Get path to given Flutter asset
                let key = FlutterDartProject.lookupKey(forAsset: dict_node["uri"] as! String)
                // Add object to scene
                if let node: SCNNode = self.modelBuilder.makeNodeFromGltf(
                    name: dict_node["name"] as! String, modelPath: key,
                    transformation: dict_node["transformation"] as? [NSNumber])
                {
                    attachNodeToAnchorOrScene(node)
                } else {
                    self.sessionManagerChannel.invokeMethod(
                        "onError",
                        arguments: ["Unable to load renderable \(dict_node["uri"] as! String)"])
                    promise(.success(false))
                }
                break
            case 1:  // GLB Model from the web
                // Add object to scene
                self.modelBuilder.makeNodeFromWebGlb(
                    name: dict_node["name"] as! String, modelURL: dict_node["uri"] as! String,
                    transformation: dict_node["transformation"] as? [NSNumber]
                )
                .receive(on: DispatchQueue.main)  // The download finishes on a background thread
                .sink(
                    receiveCompletion: {
                        completion in print("Async Model Downloading Task completed: ", completion)
                    },
                    receiveValue: { val in
                        if let node: SCNNode = val {
                            attachNodeToAnchorOrScene(node)
                        } else {
                            self.sessionManagerChannel.invokeMethod(
                                "onError",
                                arguments: [
                                    "Unable to load renderable \(dict_node["name"] as! String)"
                                ])
                            promise(.success(false))
                        }
                    }
                ).store(in: &self.cancellableCollection)
                break
            case 2:  // GLB Model from the app's documents folder
                // Get path to given file system asset
                let paths = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)
                let documentsDirectory = paths[0]
                let targetPath = documentsDirectory.appendingPathComponent(
                    dict_node["uri"] as! String
                ).path

                // Add object to scene
                if let node: SCNNode = self.modelBuilder.makeNodeFromFileSystemGLB(
                    name: dict_node["name"] as! String, modelPath: targetPath,
                    transformation: dict_node["transformation"] as? [NSNumber])
                {
                    attachNodeToAnchorOrScene(node)
                } else {
                    self.sessionManagerChannel.invokeMethod(
                        "onError",
                        arguments: ["Unable to load renderable \(dict_node["uri"] as! String)"])
                    promise(.success(false))
                }
                break
            case 3:  //fileSystemAppFolderGLTF2
                // Get path to given file system asset
                let paths = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)
                let documentsDirectory = paths[0]
                let targetPath = documentsDirectory.appendingPathComponent(
                    dict_node["uri"] as! String
                ).path

                // Add object to scene
                if let node: SCNNode = self.modelBuilder.makeNodeFromFileSystemGltf(
                    name: dict_node["name"] as! String, modelPath: targetPath,
                    transformation: dict_node["transformation"] as? [NSNumber])
                {
                    attachNodeToAnchorOrScene(node)
                } else {
                    self.sessionManagerChannel.invokeMethod(
                        "onError",
                        arguments: ["Unable to load renderable \(dict_node["uri"] as! String)"])
                    promise(.success(false))
                }
                break
            default:
                promise(.success(false))
            }

        }
    }

    func transformNode(name: String, transform: [NSNumber]) {
        let node =
            sceneView.scene.rootNode.childNode(withName: name, recursively: true)
            ?? pendingNodes.first(where: { $0.node.name == name })?.node
        node?.transform = deserializeMatrix4(transform)
    }

    @objc func handleTap(_ recognizer: UITapGestureRecognizer) {
        guard let sceneView = recognizer.view as? ARSCNView else {
            return
        }
        parseTouchLocation(
            touchLocation: recognizer.location(in: sceneView), returnHitResult: false)
    }

    func parseTouchLocation(touchLocation: CGPoint, returnHitResult: Bool) -> Any? {
        let allHitResults = sceneView.hitTest(
            touchLocation,
            options: [SCNHitTestOption.searchMode: SCNHitTestSearchMode.closest.rawValue])
        // Because 3D model loading can lead to composed nodes, we have to traverse through a node's parent until the parent node with the name assigned by the Flutter API is found
        let nodeHitResults: [String] = allHitResults.compactMap {
            nearestParentWithNameStart(node: $0.node, characters: "[#")?.name
        }
        if nodeHitResults.count != 0 && !returnHitResult {
            self.objectManagerChannel.invokeMethod(
                "onNodeTap", arguments: Array(Set(nodeHitResults)))  // Chaining of Array and Set is used to remove duplicates
            return nil
        }

        let planeTypes: ARHitTestResult.ResultType
        if #available(iOS 11.3, *) {
            planeTypes = ARHitTestResult.ResultType([.existingPlaneUsingGeometry, .featurePoint])
        } else {
            planeTypes = ARHitTestResult.ResultType([.existingPlaneUsingExtent, .featurePoint])
        }

        let planeAndPointHitResults = sceneView.hitTest(touchLocation, types: planeTypes)

        // store the alignment of the tapped plane anchor so we can refer to is later when transforming the node
        if planeAndPointHitResults.count > 0,
            let hitAnchor = planeAndPointHitResults.first?.anchor as? ARPlaneAnchor
        {
            self.tappedPlaneAnchorAlignment = hitAnchor.alignment
        }

        let serializedPlaneAndPointHitResults = planeAndPointHitResults.map {
            serializeHitResult($0)
        }
        if serializedPlaneAndPointHitResults.count != 0 {

            if returnHitResult {
                return serializedPlaneAndPointHitResults
            } else {
                self.sessionManagerChannel.invokeMethod(
                    "onPlaneOrPointTap", arguments: serializedPlaneAndPointHitResults)
            }

        }
        return nil
    }

    @objc func handlePan(_ recognizer: UIPanGestureRecognizer) {
        guard let sceneView = recognizer.view as? ARSCNView else {
            return
        }

        // State Begins
        if recognizer.state == UIGestureRecognizer.State.began {
            panStartLocation = recognizer.location(in: sceneView)
            if let startLocation = panStartLocation {
                let allHitResults = sceneView.hitTest(
                    startLocation,
                    options: [SCNHitTestOption.searchMode: SCNHitTestSearchMode.closest.rawValue])
                // Because 3D model loading can lead to composed nodes, we have to traverse through a node's parent until the parent node with the name assigned by the Flutter API is found
                let nodeHitResults: [String] = allHitResults.compactMap {
                    if let nearestNode = nearestParentWithNameStart(node: $0.node, characters: "[#")
                    {
                        panningNode = nearestNode
                        return nearestNode.name
                    } else {
                        return nil
                    }
                }
                if nodeHitResults.count != 0 && panningNode != nil {
                    panningNodeCurrentWorldLocation = panningNode!.worldPosition
                    self.objectManagerChannel.invokeMethod(
                        "onPanStart", arguments: panningNode!.name)  // Chaining of Array and Set is used to remove duplicates
                    return
                }
            }
        }
        // State Changes
        if recognizer.state == UIGestureRecognizer.State.changed {
            // the velocity of the gesture is how fast it is moving. This can be used to translate the position of the node.
            panCurrentVelocity = recognizer.velocity(in: sceneView)
            panCurrentLocation = recognizer.location(in: sceneView)
            panCurrentTranslation = recognizer.translation(in: sceneView)

            if let panLoc = panCurrentLocation, let panNode = panningNode {
                if let query = sceneView.raycastQuery(
                    from: panLoc, allowing: .estimatedPlane, alignment: .any)
                {
                    guard let result = self.sceneView.session.raycast(query).first else {
                        return
                    }
                    let posX = result.worldTransform.columns.3.x
                    let posY = result.worldTransform.columns.3.y
                    let posZ = result.worldTransform.columns.3.z
                    panNode.worldPosition = SCNVector3(posX, posY, posZ)
                }
                self.objectManagerChannel.invokeMethod("onPanChange", arguments: panNode.name)
            }
        }
        // State Ended
        if recognizer.state == UIGestureRecognizer.State.ended {
            // kill variables
            panStartLocation = nil
            panCurrentLocation = nil
            self.objectManagerChannel.invokeMethod(
                "onPanEnd", arguments: serializeLocalTransformation(node: panningNode))
            panningNode = nil
        }
    }

    @objc func handleRotation(_ recognizer: UIRotationGestureRecognizer) {
        guard let sceneView = recognizer.view as? ARSCNView else {
            return
        }

        // State Begins
        if recognizer.state == UIGestureRecognizer.State.began {
            rotationStartLocation = recognizer.location(in: sceneView)
            if let startLocation = rotationStartLocation {
                let allHitResults = sceneView.hitTest(
                    startLocation,
                    options: [SCNHitTestOption.searchMode: SCNHitTestSearchMode.closest.rawValue])
                // Because 3D model loading can lead to composed nodes, we have to traverse through a node's parent until the parent node with the name assigned by the Flutter API is found
                let nodeHitResults: [String] = allHitResults.compactMap {
                    if let nearestNode = nearestParentWithNameStart(node: $0.node, characters: "[#")
                    {
                        panningNode = nearestNode
                        return nearestNode.name
                    } else {
                        return nil
                    }
                }
                if nodeHitResults.count != 0 && panningNode != nil {
                    self.objectManagerChannel.invokeMethod(
                        "onRotationStart", arguments: panningNode!.name)  // Chaining of Array and Set is used to remove duplicates
                    return
                }
            }
        }
        // State Changes
        if recognizer.state == UIGestureRecognizer.State.changed {
            // the velocity of the gesture is how fast it is moving. This can be used to translate the position of the node.
            rotation = recognizer.rotation
            rotationVelocity = recognizer.velocity

            if let r = rotationVelocity, let panNode = panningNode {
                // velocity needs to be reduced substantially otherwise the rotation change seems too fast as radians; also needs inverting to match the movement of the fingers as they rotate on the screen
                let r2 = (r * 0.01) * -1
                let nodeRotation = panNode.rotation
                let rotation: SCNQuaternion!
                let planeAlignment = self.tappedPlaneAnchorAlignment
                if planeAlignment == .horizontal {
                    rotation = SCNQuaternion(x: 0, y: 1, z: 0, w: nodeRotation.w + Float(r2))  // quickest way to convert screen into world positions (meters)
                } else {
                    rotation = SCNQuaternion(x: 0, y: 0, z: 1, w: nodeRotation.w + Float(r2))  // quickest way to convert screen into world positions (meters)
                }
                panNode.rotation = rotation
                self.objectManagerChannel.invokeMethod("onRotationChange", arguments: panNode.name)
            }

            // update position of panning node if it has been created
            // panningNode.position + the gesture delta
        }
        // State Ended
        if recognizer.state == UIGestureRecognizer.State.ended {
            // kill variables
            rotation = nil
            rotationVelocity = nil
            self.objectManagerChannel.invokeMethod(
                "onRotationEnd", arguments: serializeLocalTransformation(node: panningNode))
            panningNode = nil
        }

    }

    // Recursive helper function to traverse a node's parents until a node with a name starting with the specified characters is found
    func nearestParentWithNameStart(node: SCNNode?, characters: String) -> SCNNode? {
        if let nodeNamePrefix = node?.name?.prefix(characters.count) {
            if nodeNamePrefix == characters { return node }
        }
        if let parent = node?.parent {
            return nearestParentWithNameStart(node: parent, characters: characters)
        }
        return nil
    }

    func addPlaneAnchor(transform: [NSNumber], name: String) {
        let arAnchor = ARAnchor(transform: simd_float4x4(deserializeMatrix4(transform)))
        anchorCollection[name] = arAnchor
        sceneView.session.add(anchor: arAnchor)
    }

    func deleteAnchor(anchorName: String) {
        if let anchor = anchorCollection[anchorName] {
            // Delete all child nodes
            if var attachedNodes = sceneView.node(for: anchor)?.childNodes {
                attachedNodes.removeAll()
            }
            resolvePendingNodes(where: { $0.anchorIdentifier == anchor.identifier }, attachTo: nil)
            // Remove anchor
            sceneView.session.remove(anchor: anchor)
            // Update bookkeeping
            anchorCollection.removeValue(forKey: anchorName)
        }
    }

    private class cloudAnchorUploadedListener: CloudAnchorListener {
        private weak var parent: IosARView?  // Owns this listener through its cloudAnchorHandler

        init(parent: IosARView) {
            self.parent = parent
        }

        func onCloudTaskComplete(anchorName: String?, anchor: GARAnchor?) {
            guard let parent = parent else { return }
            if let cloudState = anchor?.cloudState {
                if cloudState == GARCloudAnchorState.success {
                    var args = [String: String?]()
                    args["name"] = anchorName
                    args["cloudanchorid"] = anchor?.cloudIdentifier
                    parent.anchorManagerChannel.invokeMethod(
                        "onCloudAnchorUploaded", arguments: args)
                } else {
                    print(
                        "Error uploading anchor, state: \(parent.decodeCloudAnchorState(state: cloudState))"
                    )
                    parent.sessionManagerChannel.invokeMethod(
                        "onError",
                        arguments: [
                            "Error uploading anchor, state: \(parent.decodeCloudAnchorState(state: cloudState))"
                        ])
                    return
                }
            }
        }
    }

    // Replies to [result] whether the anchor could be downloaded
    private class cloudAnchorDownloadedListener: CloudAnchorListener {
        private weak var parent: IosARView?  // Owns this listener through its cloudAnchorHandler
        private let result: FlutterResult

        init(parent: IosARView, result: @escaping FlutterResult) {
            self.parent = parent
            self.result = result
        }

        func onCloudTaskComplete(anchorName: String?, anchor: GARAnchor?) {
            guard let parent = parent else { return }
            result(anchor?.cloudState == GARCloudAnchorState.success)
            if let cloudState = anchor?.cloudState {
                if cloudState == GARCloudAnchorState.success {
                    let newAnchor = ARAnchor(transform: anchor!.transform)
                    // Register new anchor on the Flutter side of the plugin
                    // Resolved anchors have no local name, so use the cloud ID like Android does
                    parent.anchorManagerChannel.invokeMethod(
                        "onAnchorDownloadSuccess",
                        arguments: serializeAnchor(
                            anchor: newAnchor, anchorNode: nil, ganchor: anchor!,
                            name: anchorName ?? anchor!.cloudIdentifier),
                        result: { result in
                            if let anchorName = result as? String {
                                parent.sceneView.session.add(anchor: newAnchor)
                                parent.anchorCollection[anchorName] = newAnchor
                            } else {
                                parent.sessionManagerChannel.invokeMethod(
                                    "onError",
                                    arguments: [
                                        "Error while registering downloaded anchor at the AR Flutter plugin"
                                    ])
                            }

                        })
                } else {
                    print("Error downloading anchor, state \(cloudState)")
                    parent.sessionManagerChannel.invokeMethod(
                        "onError", arguments: ["Error downloading anchor, state \(cloudState)"])
                    return
                }
            }
        }
    }

    func decodeCloudAnchorState(state: GARCloudAnchorState) -> String {
        switch state {
        case .errorCloudIdNotFound:
            return "Cloud anchor id not found"
        case .errorHostingDatasetProcessingFailed:
            return "Dataset processing failed, feature map insufficient"
        case .errorHostingServiceUnavailable:
            return "Hosting service unavailable"
        case .errorInternal:
            return "Internal error"
        case .errorNotAuthorized:
            return "Authentication failed: Not Authorized"
        case .errorResolvingSdkVersionTooNew:
            return "Resolving Sdk version too new"
        case .errorResolvingSdkVersionTooOld:
            return "Resolving Sdk version too old"
        case .errorResourceExhausted:
            return " Resource exhausted"
        case .none:
            return "Empty state"
        case .taskInProgress:
            return "Task in progress"
        case .success:
            return "Success"
        case .errorServiceUnavailable:
            return "Cloud Anchor Service unavailable"
        case .errorResolvingLocalizationNoMatch:
            return "No match"
        @unknown default:
            return "Unknown"
        }
    }
}

// ---------------------- ARCoachingOverlayViewDelegate ---------------------------------------

extension IosARView: ARCoachingOverlayViewDelegate {

    func coachingOverlayViewWillActivate(_ coachingOverlayView: ARCoachingOverlayView) {
        // use this delegate method to hide anything in the UI that could cover the coaching overlay view
    }

    func coachingOverlayViewDidRequestSessionReset(_ coachingOverlayView: ARCoachingOverlayView) {
        // Reset the session.
        self.sceneView.session.run(configuration, options: [.resetTracking])
    }
}
