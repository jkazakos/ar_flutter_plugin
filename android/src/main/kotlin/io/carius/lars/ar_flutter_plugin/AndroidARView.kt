package io.carius.lars.ar_flutter_plugin

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import android.opengl.GLES20
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Choreographer
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import com.google.ar.core.*
import com.google.ar.core.exceptions.*
import com.google.ar.sceneform.*
import com.google.ar.sceneform.math.Vector3
import com.google.ar.sceneform.ux.*
import io.carius.lars.ar_flutter_plugin.Serialization.deserializeMatrix4
import io.carius.lars.ar_flutter_plugin.Serialization.deserializeTransformation
import io.carius.lars.ar_flutter_plugin.Serialization.serializeAnchor
import io.carius.lars.ar_flutter_plugin.Serialization.serializeGeospatialAnchor
import io.carius.lars.ar_flutter_plugin.Serialization.serializeHitResult
import io.carius.lars.ar_flutter_plugin.Serialization.serializePose
import io.flutter.FlutterInjector
import io.flutter.embedding.engine.loader.FlutterLoader
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.platform.PlatformView
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.FloatBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.UUID
import com.google.ar.sceneform.assets.RenderableSource
import com.google.ar.sceneform.math.Quaternion

import android.R
import com.google.ar.sceneform.rendering.*

import android.view.ViewGroup

import com.google.ar.core.TrackingState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread


// The texture that ARCore puts the camera images in, and the one that Filament reads them from
private class CameraTexture(val id: Int, val texture: ExternalTexture)

private class ReleasableArSceneView(context: Context) : ArSceneView(context) {
    companion object {
        // The camera textures of released views, for the next ones. Filament writes to memory it has
        // already freed when it destroys one, which crashes the app at some later moment. Destroying
        // the rendering engine does the same, so that is never destroyed either
        private val freeCameraTextures = ArrayDeque<CameraTexture>()

        // Sceneform doesn't give access to these. Its own rules keep their names in minified apps
        private val cameraTextureId = privateField(ArSceneView::class.java, "cameraTextureId")
        private val cameraStream = privateField(ArSceneView::class.java, "cameraStream")
        private val streamTexture = privateField(CameraStream::class.java, "cameraTexture")
        private val streamHasTexture = privateField(CameraStream::class.java, "isTextureInitialized")

        private fun privateField(owner: Class<*>, name: String) =
            owner.getDeclaredField(name).apply { isAccessible = true }
    }

    private var isReleased = false

    init {
        freeCameraTextures.removeFirstOrNull()?.let {
            GLES20.glDeleteTextures(1, intArrayOf(cameraTextureId.getInt(this)), 0)
            cameraTextureId.setInt(this, it.id)
            val stream = cameraStream.get(this) as CameraStream
            streamTexture.set(stream, it.texture)
            streamHasTexture.setBoolean(stream, true)
            // Does nothing if the material is still loading, which sets it afterwards
            stream.setCameraMaterialToDefault()
        }
    }

    // Destroys the view without pausing its session, which nothing here uses anymore after this
    fun release() {
        isReleased = true
        // What ArSceneView.pause does, apart from the session
        Choreographer.getInstance().removeFrameCallback(this)
        renderer?.onPause()
        // Without a texture, the view never got a camera image
        (streamTexture.get(cameraStream.get(this)) as ExternalTexture?)?.let {
            freeCameraTextures.add(CameraTexture(cameraTextureId.getInt(this), it))
        }
        destroy()
    }

    // A resume that was still opening the camera at the release starts the frames afterwards
    override fun doFrame(frameTimeNanos: Long) {
        if (!isReleased) super.doFrame(frameTimeNanos)
    }

    // Draws nothing until the first camera image. A used camera texture still has the last image of
    // the view before this one
    override fun onBeginFrame(frameTimeNanos: Long): Boolean =
        super.onBeginFrame(frameTimeNanos) && arFrame?.timestamp != 0L

    // A view that is still on screen is laid out after its release too, which needs the renderer
    // and passes the size to the session
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        if (!isReleased) super.onLayout(changed, left, top, right, bottom)
    }
}

internal class AndroidARView(
    val activity: Activity,
    context: Context,
    messenger: BinaryMessenger,
    id: Int
) : PlatformView {
    companion object {
        // Opens once the newest view has let go of the camera
        private var newestCameraReleased = CountDownLatch(0)
    }

    // Only one session can use the camera, so this view waits for the one before it to release it
    private val lastCameraReleased = newestCameraReleased
    private val cameraReleased = CountDownLatch(1)

    // constants
    private val TAG: String = AndroidARView::class.java.name

    // Lifecycle variables
    private var isDisposed = false
    private var mUserRequestedInstall = true
    lateinit var activityLifecycleCallbacks: Application.ActivityLifecycleCallbacks
    private val viewContext: Context

    // Runs right away on the main thread, and later on any other
    private val mainExecutor = Executor { activity.runOnUiThread(it) }

    // The last step of creating, resuming and pausing the session, see addSessionStep
    private val noSessionTask = CompletableFuture.completedFuture<Void>(null)
    private var sessionTask = noSessionTask

    // Calls from the app that arrived during a session step, in order
    private val waitingCalls = ArrayDeque<() -> Unit>()

    // Platform channels
    private val sessionManagerChannel: MethodChannel = MethodChannel(messenger, "arsession_$id")
    private val objectManagerChannel: MethodChannel = MethodChannel(messenger, "arobjects_$id")
    private val anchorManagerChannel: MethodChannel = MethodChannel(messenger, "aranchors_$id")

    // UI variables
    private lateinit var arSceneView: ReleasableArSceneView
    private val container: FrameLayout
    private lateinit var transformationSystem: TransformationSystem
    private var showFeaturePoints = false
    private var showAnimatedGuide = false
    private lateinit var animatedGuide: View
    private var pointCloudNode = Node()
    private var worldOriginNode = Node()

    // Setting defaults
    private var enableRotation = false
    private var enablePans = false
    private var keepNodeSelected = true;
    private var footprintSelectionVisualizer = FootprintSelectionVisualizer()

    // Model builder
    private var modelBuilder = ArModelBuilder()

    // Cloud anchor handler
    private lateinit var cloudAnchorHandler: CloudAnchorHandler

    private lateinit var sceneUpdateListener: com.google.ar.sceneform.Scene.OnUpdateListener
    private lateinit var onNodeTapListener: com.google.ar.sceneform.Scene.OnPeekTouchListener

    // Method channel handlers
    private val onSessionMethodCall =
        object : MethodChannel.MethodCallHandler {
            override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
                Log.d(TAG, "AndroidARView onsessionmethodcall reveived a call!")
                when (call.method) {
                    "init" -> {
                        initializeARView(call, result)
                    }

                    "getAnchorPose" -> {
                        val anchorNode =
                            arSceneView.scene.findByName(call.argument("anchorId")) as AnchorNode?
                        if (anchorNode != null) {
                            result.success(serializePose(anchorNode.anchor!!.pose))
                        } else {
                            result.error("Error", "could not get anchor pose", null)
                        }
                    }

                    "getCameraPose" -> {
                        val cameraPose = arSceneView.arFrame?.camera?.displayOrientedPose
                        if (cameraPose != null) {
                            result.success(serializePose(cameraPose))
                        } else {
                            result.error("Error", "could not get camera pose", null)
                        }
                    }

                    "checkEarthTracking" -> {
                        val session = arSceneView.session
                        if (session == null) {
                            result.error(
                                "SESSION_NOT_INITIALIZED",
                                "AR session is not initialized.",
                                null
                            )
                            return
                        }
                        val earth = session.earth
                        if (earth == null) {
                            result.error(
                                "EARTH_NOT_INITIALIZED",
                                "Earth object is not initialized.",
                                null
                            )
                            return
                        }
                        // Create a map to send back all the relevant information
                        val resultMap = HashMap<String, String>()
                        resultMap["trackingState"] =
                            earth.trackingState.name // Convert enum to string
                        resultMap["earthState"] =
                            earth.earthState.name       // Convert enum to string

                            result.success(resultMap) // Send the map back
                        }
                        "setNodeLookDirection" -> {
                            val anchorId = call.argument<String>("anchorId")
                            val dir = call.argument<List<Double>>("lookDirection")

                            if (dir == null || dir.size < 3) {
                                // Log.d("NodeDirection", "setNodeLookDirection failed: Invalid arguments")
                                result.error("Error", "Invalid arguments for setNodeLookDirection", null)
                                return
                            }

                            val anchorNode = arSceneView.scene.findByName(anchorId) as? AnchorNode
                            // Log.d("NodeDirection", "AnchorNode found: ${anchorNode != null}, type: ${anchorNode?.javaClass?.simpleName}")

                            if (anchorNode == null) {
                                // Log.d("NodeDirection", "setNodeLookDirection failed: AnchorNode not found")
                                result.error("Error", "AnchorNode not found for anchorId: $anchorId", null)
                                return
                            }
                            val childNode = anchorNode.children.firstOrNull()

                            if (childNode != null) {
                                val direction = Vector3(dir[0].toFloat(), dir[1].toFloat(), dir[2].toFloat())
                                val lookRotation = Quaternion.lookRotation(direction, Vector3.up())
                                val correction = Quaternion(Vector3.up(), +90f) // rotate -90° around Y
                                childNode.worldRotation = Quaternion.multiply(lookRotation, correction)
                                // Log.d("NodeDirection", "setNodeLookDirection succeeded for anchorId: $anchorId with direction: $direction")
                                result.success(null)
                            } else {
                                result.error("Error", "Could not apply rotation", null)
                            }
                        }
                        "placeBasedOnCoordinates" -> {
                            if (call.arguments is Map<*,*>) {
                                val cpuCoordinates = floatArrayOf((call.arguments as Map<*, *>)['x'] as Float, (call.arguments as Map<*, *>)['y'] as Float)
                                val viewCoordinates = FloatArray(2)
                                if (arSceneView.arFrame != null) {
                                    arSceneView.arFrame!!.transformCoordinates2d(
                                            Coordinates2d.IMAGE_PIXELS,
                                            cpuCoordinates,
                                            Coordinates2d.VIEW,
                                            viewCoordinates
                                    )
                                    val allHitResults = arSceneView.arFrame!!.hitTest(viewCoordinates[0], viewCoordinates[1])
                                    val planeAndPointHitResults = allHitResults.filter { ((it.trackable is Plane) || (it.trackable is Point)) }
                                    val serializedPlaneAndPointHitResults: ArrayList<HashMap<String, Any>> =
                                            ArrayList(planeAndPointHitResults.map { serializeHitResult(it) })
                                    result.success(serializedPlaneAndPointHitResults)
                                } else {
                                    result.success(null)
                                }
                            } else {
                                result.success(null)
                            }
                        }
                        "snapshot" -> {
                            var bitmap = Bitmap.createBitmap(arSceneView.width, arSceneView.height,
                                    Bitmap.Config.ARGB_8888);


                        // Create a handler thread to offload the processing of the image.
                        var handlerThread = HandlerThread("PixelCopier");
                        handlerThread.start();
                        // Make the request to copy.
                        PixelCopy.request(arSceneView, bitmap, { copyResult: Int ->
                            Log.d(TAG, "PIXELCOPY DONE")
                            if (copyResult == PixelCopy.SUCCESS) {
                                try {
                                    val mainHandler = Handler(context.mainLooper)
                                    val runnable = Runnable {
                                        val stream = ByteArrayOutputStream()
                                        bitmap.compress(Bitmap.CompressFormat.PNG, 90, stream)
                                        val data = stream.toByteArray()
                                        result.success(data)
                                    }
                                    mainHandler.post(runnable)
                                } catch (e: IOException) {
                                    result.error("e", e.message, e.stackTrace);
                                }
                            } else {
                                result.error("e", "failed to take screenshot", null);
                            }
                            handlerThread.quitSafely();
                        }, Handler(handlerThread.looper));
                    }

                    "dispose" -> {
                        close()
                        result.success(null)
                    }

                    else -> result.notImplemented()
                }
            }
        }
    private val onObjectMethodCall =
        object : MethodChannel.MethodCallHandler {
            override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
                Log.d(TAG, "AndroidARView onobjectmethodcall reveived a call!")
                when (call.method) {
                    "init" -> {
                        // objectManagerChannel.invokeMethod("onError", listOf("ObjectTEST from
                        // Android"))
                        result.success(null)
                    }

                    "addNode" -> {
                        val dict_node: HashMap<String, Any>? =
                            call.arguments<HashMap<String, Any>>()
                        if (dict_node != null) {
                            addNode(dict_node).thenAccept { status: Boolean ->
                                result.success(status)
                            }.exceptionally { throwable ->
                                result.error("e", throwable.message, throwable.stackTrace)
                                null
                            }
                        } else {
                            result.success(false)
                        }
                    }

                    "addNodeToPlaneAnchor" -> {
                        val dict_node: HashMap<String, Any>? =
                            call.argument<HashMap<String, Any>>("node")
                        val dict_anchor: HashMap<String, Any>? =
                            call.argument<HashMap<String, Any>>("anchor")
                        if (dict_node != null && dict_anchor != null) {
                            addNode(dict_node, dict_anchor).thenAccept { status: Boolean ->
                                result.success(status)
                            }.exceptionally { throwable ->
                                result.error("e", throwable.message, throwable.stackTrace)
                                null
                            }
                        } else {
                            result.success(false)
                        }
                    }

                    "addNodeToGeospatialAnchor" -> {
                        Log.d("GeoAnchor", "addNodeToGeospatialAnchor was called")
                        val dict_node: HashMap<String, Any>? =
                            call.argument<HashMap<String, Any>>("node")
                        val dict_anchor: HashMap<String, Any>? =
                            call.argument<HashMap<String, Any>>("anchor")
                        if (dict_node != null && dict_anchor != null) {
                            addNode(dict_node, dict_anchor).thenAccept { status: Boolean ->
                                result.success(status)
                            }.exceptionally { throwable ->
                                result.error("e", throwable.message, throwable.stackTrace)
                                null
                            }
                        } else {
                            Log.e("GeoAnchor", "dict_node or dict_anchor is null")
                            result.success(false)
                        }
                    }

                    "preloadModel" -> {
                        val loader: FlutterLoader = FlutterInjector.instance().flutterLoader()
                        val key = loader.getLookupKeyForAsset(call.argument<String>("uri")!!)
                        val type = when (call.argument<Int>("type")) {
                            0 -> RenderableSource.SourceType.GLTF2
                            4 -> RenderableSource.SourceType.GLB
                            else -> null // Not in the Flutter assets folder
                        }
                        if (type == null) {
                            result.success(false)
                        } else {
                            modelBuilder.loadAssetModel(viewContext, key, type)
                                .whenComplete { model, _ -> result.success(model != null) }
                        }
                    }

                    "removeNode" -> {
                        val nodeName: String? = call.argument<String>("name")
                        nodeName?.let {
                            if (transformationSystem.selectedNode?.name == nodeName) {
                                transformationSystem.selectNode(null)
                                keepNodeSelected = true
                            }
                            arSceneView.scene.findByName(nodeName)?.setParent(null)
                        }
                        result.success(null)
                    }

                    "transformationChanged" -> {
                        val nodeName: String? = call.argument<String>("name")
                        val newTransformation: ArrayList<Double>? =
                            call.argument<ArrayList<Double>>("transformation")
                        nodeName?.let { name ->
                            newTransformation?.let { transform ->
                                transformNode(name, transform)
                            }
                        }
                        result.success(null)
                    }

                    else -> result.notImplemented()
                }
            }
        }
    private val onAnchorMethodCall =
        object : MethodChannel.MethodCallHandler {
            override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
                when (call.method) {
                    "addAnchor" -> {
                        val anchorType: Int? = call.argument<Int>("type")
                        if (anchorType != null) {
                            when (anchorType) {
                                0 -> { // Plane Anchor
                                    val transform: ArrayList<Double>? =
                                        call.argument<ArrayList<Double>>("transformation")
                                    val name: String? = call.argument<String>("name")
                                    if (name != null && transform != null) {
                                        result.success(addPlaneAnchor(transform, name))
                                    } else {
                                        result.success(false)
                                    }

                                }

                                1 -> { // Geospatial Anchor
                                    Log.d("GeoAnchor", "addAnchor called for Geospatial Anchor")
                                    val latitude: Double? = call.argument<Double>("latitude")
                                    val longitude: Double? = call.argument<Double>("longitude")
                                    val altitudeAboveTerrain: Double? = call.argument<Double>("altitude")
                                    val name: String? = call.argument<String>("name")
                                    val cloudanchorid: String? = call.argument<String>("cloudanchorid")
                                    val qx = call.argument<Double>("qx")
                                    val qy = call.argument<Double>("qy")
                                    val qz = call.argument<Double>("qz")
                                    val qw = call.argument<Double>("qw")

                                    if (latitude == null || longitude == null || altitudeAboveTerrain == null || name == null || qx == null || qy == null || qz == null || qw == null) {
                                        Log.w(
                                            "GeoAnchor",
                                            "Missing lat, long, alt, name or quaternion arguments."
                                        )
                                        result.error("Error", "Missing arguments for geospatial anchor.", null)
                                        return
                                    }

                                    Log.d(
                                        "GeoAnchor",
                                        "Received arguments: lat=$latitude, lon=$longitude, alt=$altitudeAboveTerrain, name=$name, qx=$qx, qy=$qy, qz=$qz, qw=$qw"
                                    )

                                    if (arSceneView.session?.earth?.trackingState != TrackingState.TRACKING) {
                                        Log.w("GeoAnchor", "Earth not tracking.")
                                        result.error("EARTH_NOT_TRACKING", "Earth not tracking.", null)
                                        return
                                    }

                                    val anchor = addGeospatialAnchor(
                                        latitude,
                                        longitude,
                                        altitudeAboveTerrain,
                                        qx,
                                        qy,
                                        qz,
                                        qw
                                    )

                                    if (anchor == null) {
                                        Log.e("GeoAnchor", "Failed to create geospatial anchor.")
                                        result.error("Error", "Failed to create geospatial anchor.", null)
                                        return
                                    }

                                    Log.d("GeoAnchor", "✅ Geospatial anchor created successfully.")

                                    // Create AnchorNode
                                    val anchorNode = AnchorNode(anchor)
                                    anchorNode.name = name
                                    // Add it to the scene
                                    arSceneView.scene.addChild(anchorNode)

                                    Log.d("GeoAnchor", "✅ Node placed and stored with name: $name")

                                    val serialized = serializeGeospatialAnchor(
                                        anchor,
                                        anchorNode,
                                        name,
                                        latitude,
                                        longitude,
                                        altitudeAboveTerrain,
                                        cloudanchorid,
                                        qx.toFloat(), qy.toFloat(), qz.toFloat(), qw.toFloat()
                                    )
                                    Log.d("GeoAnchor", "Sending serialized anchor data: $serialized")
                                    result.success(serialized)
                                    Log.i("GeoAnchor", "addAnchor exited successfully for Geospatial Anchor.")
                                }

                                else -> result.success(false)
                            }
                        } else {
                            result.success(false)
                        }
                    }

                    "removeAnchor" -> {
                        val anchorName: String? = call.argument<String>("name")
                        anchorName?.let { name ->
                            removeAnchor(name)
                        }
                        result.success(null)
                    }

                    "initGoogleCloudAnchorMode" -> {
                        if (arSceneView.session != null) {
                            val config = Config(arSceneView.session)
                            // A new config detects planes by default: keep the mode set by "init"
                            config.planeFindingMode = arSceneView.session!!.config.planeFindingMode
                            config.cloudAnchorMode = Config.CloudAnchorMode.ENABLED
                            config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                            config.focusMode = Config.FocusMode.AUTO
                            arSceneView.session?.configure(config)

                            cloudAnchorHandler = CloudAnchorHandler(arSceneView.session!!)

                            Log.d(TAG, "Set new config")
                        } else {
                            sessionManagerChannel.invokeMethod(
                                "onError",
                                listOf("Error initializing cloud anchor mode: Session is null")
                            )
                        }
                        result.success(null)
                    }

                    "initGeospatialMode" -> {
                        if (arSceneView.session != null) {
                            val config = arSceneView.session!!.config
                            // A new session is already in this mode, unless
                            // "initGoogleCloudAnchorMode" turned it off
                            if (config.geospatialMode != Config.GeospatialMode.ENABLED) {
                                config.geospatialMode = Config.GeospatialMode.ENABLED
                                arSceneView.session?.configure(config)
                            }

                            cloudAnchorHandler = CloudAnchorHandler(arSceneView.session!!)
                        } else {
                            sessionManagerChannel.invokeMethod(
                                "onError",
                                listOf("Error initializing cloud anchor mode: Session is null")
                            )
                        }
                        result.success(null)
                    }

                    "uploadAnchor" -> {
                        val anchorName: String? = call.argument<String>("name")
                        val ttl: Int? = call.argument<Int>("ttl")
                        val anchor = (arSceneView.scene.findByName(anchorName) as AnchorNode?)?.anchor
                        if (anchorName != null && anchor != null && ttl != null) {
                            cloudAnchorHandler.hostCloudAnchorWithTtl(
                                anchorName,
                                anchor,
                                cloudAnchorUploadedListener(),
                                ttl
                            )
                            result.success(true)
                        } else {
                            result.success(false)
                        }
                    }

                    "downloadAnchor" -> {
                        val anchorId: String? = call.argument<String>("cloudanchorid")
                        if (anchorId != null) {
                            cloudAnchorHandler.resolveCloudAnchor(
                                anchorId,
                                cloudAnchorDownloadedListener(result)
                            )
                        } else {
                            result.success(false)
                        }
                    }

                    else -> result.notImplemented()
                }
            }
        }

    override fun getView(): View {
        return container
    }

    // Called by Flutter, once the view is off the screen
    override fun dispose() {
        close()
        // The container can stay in memory, see where it is created. Without this it would keep the
        // context of its virtual display too, which has its own resources and system services
        container.onFocusChangeListener = null
        (viewContext as? MutableContextWrapper)?.baseContext = activity.applicationContext
    }

    // Also called for ARSessionManager.dispose, while the view can still be on the screen
    private fun close() {
        if (isDisposed) return
        isDisposed = true
        // Destroy AR session
        Log.d(TAG, "dispose called")
        // The application and the messenger outlive this view, so anything still registered with
        // them would keep it, its scene and its session in memory
        activity.application.unregisterActivityLifecycleCallbacks(activityLifecycleCallbacks)
        sessionManagerChannel.setMethodCallHandler(null)
        objectManagerChannel.setMethodCallHandler(null)
        anchorManagerChannel.setMethodCallHandler(null)
        waitingCalls.clear()
        try {
            hideAnimatedGuide()
            onDestroy()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    init {

        Log.d(TAG, "Initializing AndroidARView")
        newestCameraReleased = cameraReleased
        viewContext = context

        arSceneView = ReleasableArSceneView(context)
        // With an accessibility service on, Flutter keeps every view it gets until the app closes.
        // That should only be an empty one, so the scene is taken out of it in onDestroy
        container = FrameLayout(context).apply { addView(arSceneView) }

        setupLifeCycle(context)

        sessionManagerChannel.setMethodCallHandler(whenSessionIdle(onSessionMethodCall))
        objectManagerChannel.setMethodCallHandler(whenSessionIdle(onObjectMethodCall))
        anchorManagerChannel.setMethodCallHandler(whenSessionIdle(onAnchorMethodCall))

        //Original visualizer: com.google.ar.sceneform.ux.R.raw.sceneform_footprint

        MaterialFactory.makeTransparentWithColor(context, Color(255f, 255f, 255f, 0.3f))
            .thenAccept { mat ->
                footprintSelectionVisualizer.footprintRenderable =
                    ShapeFactory.makeCylinder(0.7f, 0.05f, Vector3(0f, 0f, 0f), mat)
            }

        transformationSystem =
            TransformationSystem(
                activity.resources.displayMetrics,
                footprintSelectionVisualizer
            )

        onResume() // call onResume once to setup initial session
        // TODO: find out why this does not happen automatically
    }

    private fun setupLifeCycle(context: Context) {
        activityLifecycleCallbacks =
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(
                    activity: Activity,
                    savedInstanceState: Bundle?
                ) {
                    Log.d(TAG, "onActivityCreated")
                }

                override fun onActivityStarted(activity: Activity) {
                    Log.d(TAG, "onActivityStarted")
                }

                override fun onActivityResumed(activity: Activity) {
                    Log.d(TAG, "onActivityResumed")
                    onResume()
                }

                override fun onActivityPaused(activity: Activity) {
                    Log.d(TAG, "onActivityPaused")
                    onPause()
                }

                override fun onActivityStopped(activity: Activity) {
                    Log.d(TAG, "onActivityStopped")
                    // onStopped()
                    onPause()
                }

                override fun onActivitySaveInstanceState(
                    activity: Activity,
                    outState: Bundle
                ) {
                }

                override fun onActivityDestroyed(activity: Activity) {
                    Log.d(TAG, "onActivityDestroyed")
//                        onPause()
//                        onDestroy()
                }
            }

        activity.application.registerActivityLifecycleCallbacks(this.activityLifecycleCallbacks)
    }

    fun onResume() {
        addSessionStep {
            when {
                arSceneView.session != null -> resumeSession()
                requestArCoreInstall() -> createSession()
                else -> noSessionTask
            }
        }
    }

    fun onPause() {
        hideAnimatedGuide()
        addSessionStep {
            arSceneView.pauseAsync { pause -> thread(name = "ARSessionPause") { pause.run() } }
        }
    }

    // Runs [step] on the main thread, once the steps before it are done. Most of a step happens in
    // the background, since creating a session and opening the camera would freeze the app
    private fun addSessionStep(step: () -> CompletableFuture<Void>) {
        val task = sessionTask
            .handle<Void> { _, _ -> null } // A step that failed doesn't stop the ones after it
            .thenComposeAsync({ if (isDisposed) noSessionTask else step() }, mainExecutor)
        sessionTask = task
        task.whenCompleteAsync({ _, _ ->
            while (sessionTask.isDone && waitingCalls.isNotEmpty()) waitingCalls.removeFirst()()
        }, mainExecutor)
    }

    // Returns whether ARCore is installed. If it isn't, this asks the user to install it
    private fun requestArCoreInstall(): Boolean {
        try {
            if (ArCoreApk.getInstance().requestInstall(activity, mUserRequestedInstall) ==
                ArCoreApk.InstallStatus.INSTALLED
            ) {
                return true
            }
            Log.d(TAG, "Install of ArCore APK requested")
            // Ensures next invocation of requestInstall() will either return
            // INSTALLED or throw an exception.
            mUserRequestedInstall = false
        } catch (e: Exception) {
            showSessionError(e)
        }
        return false
    }

    private fun createSession(): CompletableFuture<Void> {
        Log.d(TAG, "ARSceneView session is null. Trying to initialize")
        val created = CompletableFuture.supplyAsync({
            val session = Session(activity)
            val config = Config(session)
            config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
            config.focusMode = Config.FocusMode.AUTO
            // A new config detects planes by default: leave it to "init" to turn that on
            config.planeFindingMode = Config.PlaneFindingMode.DISABLED
            // Enable Geospatial mode here
            config.geospatialMode = Config.GeospatialMode.ENABLED
            // Optional: Enabling cloud anchors if needed
            config.cloudAnchorMode = Config.CloudAnchorMode.ENABLED

            session.configure(config)
            session
        }, { create -> thread(name = "ARSessionCreate") { create.run() } })

        return created.handleAsync({ session, throwable ->
            if (throwable != null) {
                showSessionError(throwable)
                noSessionTask
            } else if (isDisposed) {
                // Closed before it was ever resumed, so it doesn't have the camera
                thread(name = "ARSessionClose") { session.close() }
                noSessionTask
            } else {
                arSceneView.setupSession(session)
                resumeSession()
            }
        }, mainExecutor).thenCompose { it }
    }

    private fun showSessionError(throwable: Throwable) {
        Log.d(TAG, "Unable to create the AR session: $throwable")
        if (isDisposed) return
        val message = when (val cause = (throwable as? CompletionException)?.cause ?: throwable) {
            is UnavailableUserDeclinedInstallationException ->
                "TODO: handle exception " + cause.localizedMessage
            is UnavailableArcoreNotInstalledException -> "Please install ARCore"
            is UnavailableApkTooOldException -> "Please update ARCore"
            is UnavailableSdkTooOldException -> "Please update this app"
            is UnavailableDeviceNotCompatibleException -> "This device does not support AR"
            else -> "Failed to create AR session"
        }
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    private fun resumeSession(): CompletableFuture<Void> {
        val lastCameraReleased = lastCameraReleased
        val resumed = arSceneView.resumeAsync { resume ->
            thread(name = "ARSessionResume") {
                lastCameraReleased.await(5, TimeUnit.SECONDS)
                resume.run()
            }
        }
        resumed.whenCompleteAsync({ _, throwable ->
            if (throwable != null) {
                Log.d(TAG, "Unable to resume the AR session: $throwable")
                val causes = generateSequence(throwable) { it.cause }
                if (!isDisposed && causes.any { it is CameraNotAvailableException }) activity.finish()
            }
        }, mainExecutor)
        return resumed
    }

    // Holds calls back during a session step, since the session can't be used until it is done
    private fun whenSessionIdle(handler: MethodChannel.MethodCallHandler) =
        MethodChannel.MethodCallHandler { call, result ->
            // Closing the view doesn't use the session, and drops the calls that are still waiting
            if (call.method == "dispose" || (sessionTask.isDone && waitingCalls.isEmpty())) {
                handler.onMethodCall(call, result)
            } else {
                waitingCalls.add {
                    // Flutter only catches exceptions of calls that are handled right away
                    try {
                        handler.onMethodCall(call, result)
                    } catch (e: RuntimeException) {
                        result.error("error", e.message, Log.getStackTraceString(e))
                    }
                }
            }
        }

    private fun hideAnimatedGuide() {
        // hide instructions view if no longer required
        if (showAnimatedGuide) {
            val view = activity.findViewById(R.id.content) as ViewGroup
            view.removeView(animatedGuide)
            showAnimatedGuide = false
        }
    }

    fun onDestroy() {
        val session = arSceneView.session
        try {
//            cloudAnchorHandler.dispose();
            // The listeners are only there once the app has initialized the view
            if (this::sceneUpdateListener.isInitialized) {
                arSceneView.scene?.removeOnUpdateListener(sceneUpdateListener)
                arSceneView.scene?.removeOnPeekTouchListener(onNodeTapListener)
            }
            arSceneView.release()
            container.removeView(arSceneView)
        } catch (e: Exception) {
            e.printStackTrace();
        }
        closeInBackground(session)
    }

    private fun closeInBackground(session: Session?) {
        val cameraReleased = cameraReleased
        // A view can be disposed of while its camera is still opening
        sessionTask.whenComplete { _, _ ->
            thread(name = "ARSessionClose") {
                try {
                    session?.pause()
                } catch (e: Exception) {
                    e.printStackTrace()
                } finally {
                    cameraReleased.countDown()
                }
                try {
                    session?.allAnchors?.forEach { it.detach() }
                    session?.close()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }

    private fun initializeARView(call: MethodCall, result: MethodChannel.Result) {
        Log.d(TAG, "initializeARView")
        // Unpack call arguments
        val argShowFeaturePoints: Boolean? = call.argument<Boolean>("showFeaturePoints")
        val argPlaneDetectionConfig: Int? = call.argument<Int>("planeDetectionConfig")
        val argShowPlanes: Boolean? = call.argument<Boolean>("showPlanes")
        val argCustomPlaneTexturePath: String? = call.argument<String>("customPlaneTexturePath")
        val argShowWorldOrigin: Boolean? = call.argument<Boolean>("showWorldOrigin")
        val argHandleTaps: Boolean? = call.argument<Boolean>("handleTaps")
        val argHandleRotation: Boolean? = call.argument<Boolean>("handleRotation")
        val argHandlePans: Boolean? = call.argument<Boolean>("handlePans")
        val argShowAnimatedGuide: Boolean? = call.argument<Boolean>("showAnimatedGuide")


        sceneUpdateListener =
            com.google.ar.sceneform.Scene.OnUpdateListener { frameTime: FrameTime ->
                // Increase the far clipping plane to render objects at greater distances
                // Do this every frame because ARCore sometimes overrides the projection matrix
                arSceneView.scene?.camera?.farClipPlane = 150f
                onFrame(frameTime)
            }
        onNodeTapListener =
            com.google.ar.sceneform.Scene.OnPeekTouchListener { hitTestResult, motionEvent ->
                //if (hitTestResult.node != null){
                //transformationSystem.selectionVisualizer.applySelectionVisual(hitTestResult.node as TransformableNode)
                //transformationSystem.selectNode(hitTestResult.node as TransformableNode)
                //}
                if (hitTestResult.node != null && motionEvent?.action == MotionEvent.ACTION_DOWN) {
                    objectManagerChannel.invokeMethod("onNodeTap", listOf(hitTestResult.node?.name))
                }
                transformationSystem.onTouch(
                    hitTestResult,
                    motionEvent
                )
            }

        arSceneView.scene?.addOnUpdateListener(sceneUpdateListener)
        arSceneView.scene?.addOnPeekTouchListener(onNodeTapListener)


        // Configure Plane scanning guide
        if (argShowAnimatedGuide == true) { // explicit comparison necessary because of nullable type
            showAnimatedGuide = true
            val view = activity.findViewById(R.id.content) as ViewGroup
            animatedGuide = activity.layoutInflater.inflate(
                com.google.ar.sceneform.ux.R.layout.sceneform_plane_discovery_layout,
                null
            )
            view.addView(animatedGuide)
        }

        // Configure feature points
        if (argShowFeaturePoints ==
            true
        ) { // explicit comparison necessary because of nullable type
            arSceneView.scene.addChild(pointCloudNode)
            showFeaturePoints = true
        } else {
            showFeaturePoints = false
            while (pointCloudNode.children?.size
                ?: 0 > 0
            ) {
                pointCloudNode.children?.first()?.setParent(null)
            }
            pointCloudNode.setParent(null)
        }

        // Configure plane detection
        val config = arSceneView.session?.config
        val planeFindingMode = when (argPlaneDetectionConfig) {
            1 -> Config.PlaneFindingMode.HORIZONTAL
            2 -> Config.PlaneFindingMode.VERTICAL
            3 -> Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
            else -> Config.PlaneFindingMode.DISABLED
        }
        if (config == null) {
            sessionManagerChannel.invokeMethod("onError", listOf("session is null"))
        } else if (config.planeFindingMode != planeFindingMode) {
            config.planeFindingMode = planeFindingMode
            arSceneView.session?.configure(config)
        }

        // Configure whether or not detected planes should be shown
        arSceneView.planeRenderer.isVisible = if (argShowPlanes == true) true else false
        // Create custom plane renderer (use supplied texture & increase radius)
        argCustomPlaneTexturePath?.let {
            val loader: FlutterLoader = FlutterInjector.instance().flutterLoader()
            val key: String = loader.getLookupKeyForAsset(it)

            val sampler =
                Texture.Sampler.builder()
                    .setMinFilter(Texture.Sampler.MinFilter.LINEAR)
                    .setWrapMode(Texture.Sampler.WrapMode.REPEAT)
                    .build()
            Texture.builder()
                .setSource(viewContext, Uri.parse(key))
                .setSampler(sampler)
                .build()
                .thenAccept { texture: Texture? ->
                    arSceneView.planeRenderer.material.thenAccept { material: Material ->
                        material.setTexture(PlaneRenderer.MATERIAL_TEXTURE, texture)
                        material.setFloat(PlaneRenderer.MATERIAL_SPOTLIGHT_RADIUS, 10f)
                    }
                }
            // Set radius to render planes in
            arSceneView.scene.addOnUpdateListener { frameTime: FrameTime? ->
                val planeRenderer = arSceneView.planeRenderer
                planeRenderer.material.thenAccept { material: Material ->
                    material.setFloat(
                        PlaneRenderer.MATERIAL_SPOTLIGHT_RADIUS,
                        10f
                    ) // Sets the radius in which to visualize planes
                }
            }
        }

        // Configure world origin
        if (argShowWorldOrigin == true) {
            worldOriginNode = modelBuilder.makeWorldOriginNode(viewContext)
            arSceneView.scene.addChild(worldOriginNode)
        } else {
            worldOriginNode.setParent(null)
        }

        // Configure Tap handling
        if (argHandleTaps == true) { // explicit comparison necessary because of nullable type
            arSceneView.scene.setOnTouchListener { hitTestResult: HitTestResult, motionEvent: MotionEvent? ->
                onTap(
                    hitTestResult,
                    motionEvent
                )
            }
        }

        // Configure gestures
        if (argHandleRotation ==
            true
        ) { // explicit comparison necessary because of nullable type
            enableRotation = true
        } else {
            enableRotation = false
        }
        if (argHandlePans ==
            true
        ) { // explicit comparison necessary because of nullable type
            enablePans = true
        } else {
            enablePans = false
        }

        result.success(null)
    }

    private fun onFrame(frameTime: FrameTime) {
        // hide instructions view if no longer required
        if (showAnimatedGuide && arSceneView.arFrame != null) {
            for (plane in arSceneView.arFrame!!.getUpdatedTrackables(Plane::class.java)) {
                if (plane.trackingState === TrackingState.TRACKING) {
                    val view = activity.findViewById(R.id.content) as ViewGroup
                    view.removeView(animatedGuide)
                    showAnimatedGuide = false
                    break
                }
            }
        }

        if (showFeaturePoints) {
            // remove points from last frame
            while (pointCloudNode.children?.size
                ?: 0 > 0
            ) {
                pointCloudNode.children?.first()?.setParent(null)
            }
            var pointCloud = arSceneView.arFrame?.acquirePointCloud()
            // Access point cloud data (returns FloatBufferw with x,y,z coordinates and confidence
            // value).
            val points = pointCloud?.getPoints() ?: FloatBuffer.allocate(0)
            // Check if there are any feature points
            if (points.limit() / 4 >= 1) {
                for (index in 0 until points.limit() / 4) {
                    // Add feature point to scene
                    val featurePoint =
                        modelBuilder.makeFeaturePointNode(
                            viewContext,
                            points.get(4 * index),
                            points.get(4 * index + 1),
                            points.get(4 * index + 2)
                        )
                    featurePoint.setParent(pointCloudNode)
                }
            }
            // Release resources
            pointCloud?.release()
        }

        if (keepNodeSelected && transformationSystem.selectedNode != null && transformationSystem.selectedNode!!.isTransforming) {
            // If the selected node is currently transforming, we want to deselect it as soon as the transformation is done
            keepNodeSelected = false
        }
        if (!keepNodeSelected && transformationSystem.selectedNode != null && !transformationSystem.selectedNode!!.isTransforming) {
            // once the transformation is done, deselect the node and allow selection of another node
            transformationSystem.selectNode(null)
            keepNodeSelected = true
        }
        if (!enablePans && !enableRotation) {
            //unselect all nodes as we do not want the selection visualizer
            transformationSystem.selectNode(null)
        }

    }

    private fun addNode(
        dict_node: HashMap<String, Any>,
        dict_anchor: HashMap<String, Any>? = null
    ): CompletableFuture<Boolean> {
        val completableFutureSuccess: CompletableFuture<Boolean> = CompletableFuture()

        try {
            when (dict_node["type"] as Int) {
                0 -> { // GLTF2 Model from Flutter asset folder
                    // Get path to given Flutter asset
                    val loader: FlutterLoader = FlutterInjector.instance().flutterLoader()
                    val key: String = loader.getLookupKeyForAsset(dict_node["uri"] as String)

                    // Add object to scene
                    modelBuilder.makeNodeFromAsset(
                        viewContext,
                        transformationSystem,
                        objectManagerChannel,
                        enablePans,
                        enableRotation,
                        dict_node["name"] as String,
                        key,
                        RenderableSource.SourceType.GLTF2,
                        deserializeTransformation(dict_node["transformation"])
                    )
                        .thenAccept { node ->
                            Log.d(TAG, "searching for " + dict_anchor.toString())
                            val anchorName: String? = dict_anchor?.get("name") as? String ?: dict_anchor?.get("cloudanchorid") as? String
                            val anchorType: Int? = dict_anchor?.get("type") as? Int
                            if (anchorName != null && anchorType != null) {
                                val anchorNode =
                                    arSceneView.scene.findByName(anchorName) as AnchorNode?
                                if (anchorNode != null) {
                                    anchorNode.addChild(node)
                                    completableFutureSuccess.complete(true)
                                } else {
                                    completableFutureSuccess.complete(false)
                                }
                            } else {
                                arSceneView.scene.addChild(node)
                                completableFutureSuccess.complete(true)
                            }
                            completableFutureSuccess.complete(false)
                        }
                        .exceptionally { throwable ->
                            // Pass error to session manager (this has to be done on the main thread if this activity)
                            val errorString = "Unable to load renderable: ${dict_node["uri"] as String}\n" +
                                    "Error: ${throwable.message}\n" +
                                    "Stack Trace:\n${Log.getStackTraceString(throwable)}" // <-- Print full stack trace
                            Log.d(TAG, errorString)
                            val mainHandler = Handler(viewContext.mainLooper)
                            val runnable = Runnable {
                                sessionManagerChannel.invokeMethod(
                                    "onError",
                                    listOf(errorString) // Send the detailed error string
                                )
                            }
                            mainHandler.post(runnable)
                            completableFutureSuccess.completeExceptionally(throwable)
                            null // return null because java expects void return (in java, void has no instance, whereas in Kotlin, this closure returns a Unit which has one instance)
                        }
                }

                1 -> { // GLB Model from the web
                    modelBuilder.makeNodeFromGlb(
                        viewContext,
                        transformationSystem,
                        objectManagerChannel,
                        enablePans,
                        enableRotation,
                        dict_node["name"] as String,
                        dict_node["uri"] as String,
                        deserializeTransformation(dict_node["transformation"])
                    )
                        .thenAccept { node ->
                            val anchorName: String? = dict_anchor?.get("name") as? String
                            val anchorType: Int? = dict_anchor?.get("type") as? Int
                            if (anchorName != null && anchorType != null) {
                                val anchorNode =
                                    arSceneView.scene.findByName(anchorName) as AnchorNode?
                                if (anchorNode != null) {
                                    anchorNode.addChild(node)
                                    completableFutureSuccess.complete(true)
                                } else {
                                    completableFutureSuccess.complete(false)
                                }
                            } else {
                                arSceneView.scene.addChild(node)
                                completableFutureSuccess.complete(true)
                            }
                            completableFutureSuccess.complete(false)
                        }
                        .exceptionally { throwable ->
                            // Pass error to session manager (this has to be done on the main thread if this activity)
                            val mainHandler = Handler(viewContext.mainLooper)
                            val runnable = Runnable {
                                sessionManagerChannel.invokeMethod(
                                    "onError",
                                    listOf("Unable to load renderable" + dict_node["uri"] as String)
                                )
                            }
                            mainHandler.post(runnable)
                            completableFutureSuccess.completeExceptionally(throwable)
                            null // return null because java expects void return (in java, void has no instance, whereas in Kotlin, this closure returns a Unit which has one instance)
                        }
                }

                2 -> { // fileSystemAppFolderGLB
                    val documentsPath = viewContext.getApplicationInfo().dataDir
                    val assetPath = documentsPath + "/app_flutter/" + dict_node["uri"] as String

                    modelBuilder.makeNodeFromGlb(
                        viewContext,
                        transformationSystem,
                        objectManagerChannel,
                        enablePans,
                        enableRotation,
                        dict_node["name"] as String,
                        assetPath,
                        deserializeTransformation(dict_node["transformation"])
                    ) //
                        .thenAccept { node ->
                            val anchorName: String? = dict_anchor?.get("name") as? String
                            val anchorType: Int? = dict_anchor?.get("type") as? Int
                            if (anchorName != null && anchorType != null) {
                                val anchorNode =
                                    arSceneView.scene.findByName(anchorName) as AnchorNode?
                                if (anchorNode != null) {
                                    anchorNode.addChild(node)
                                    completableFutureSuccess.complete(true)
                                } else {
                                    completableFutureSuccess.complete(false)
                                }
                            } else {
                                arSceneView.scene.addChild(node)
                                completableFutureSuccess.complete(true)
                            }
                            completableFutureSuccess.complete(false)
                        }
                        .exceptionally { throwable ->
                            // Pass error to session manager (this has to be done on the main thread if this activity)
                            val mainHandler = Handler(viewContext.mainLooper)
                            val runnable = Runnable {
                                sessionManagerChannel.invokeMethod(
                                    "onError",
                                    listOf("Unable to load renderable " + dict_node["uri"] as String)
                                )
                            }
                            mainHandler.post(runnable)
                            completableFutureSuccess.completeExceptionally(throwable)
                            null // return null because java expects void return (in java, void has no instance, whereas in Kotlin, this closure returns a Unit which has one instance)
                        }
                }

                3 -> { //fileSystemAppFolderGLTF2
                    // Get path to given Flutter asset
                    val documentsPath = viewContext.getApplicationInfo().dataDir
                    val assetPath = documentsPath + "/app_flutter/" + dict_node["uri"] as String

                    // Add object to scene
                    modelBuilder.makeNodeFromGltf(viewContext, transformationSystem, objectManagerChannel, enablePans, enableRotation, dict_node["name"] as String, assetPath, deserializeTransformation(dict_node["transformation"]))
                            .thenAccept{node ->
                                val anchorName: String? = dict_anchor?.get("name") as? String
                                val anchorType: Int? = dict_anchor?.get("type") as? Int
                                if (anchorName != null && anchorType != null) {
                                    val anchorNode = arSceneView.scene.findByName(anchorName) as AnchorNode?
                                    if (anchorNode != null) {
                                        anchorNode.addChild(node)
                                        completableFutureSuccess.complete(true)
                                    } else {
                                        completableFutureSuccess.complete(false)
                                    }
                                } else {
                                    arSceneView.scene.addChild(node)
                                    completableFutureSuccess.complete(true)
                                }
                                completableFutureSuccess.complete(false)
                            }
                            .exceptionally { throwable ->
                                // Pass error to session manager (this has to be done on the main thread if this activity)
                                val mainHandler = Handler(viewContext.mainLooper)
                                val runnable = Runnable {sessionManagerChannel.invokeMethod("onError", listOf("Unable to load renderable" +  dict_node["uri"] as String)) }
                                mainHandler.post(runnable)
                                completableFutureSuccess.completeExceptionally(throwable)
                                null // return null because java expects void return (in java, void has no instance, whereas in Kotlin, this closure returns a Unit which has one instance)
                            }
                }
                4 -> { // GLB Model from Flutter assets folder
                    // Get path to given Flutter asset
                    val loader: FlutterLoader = FlutterInjector.instance().flutterLoader()
                    val assetKey: String = loader.getLookupKeyForAsset(dict_node["uri"] as String)

                    modelBuilder.makeNodeFromAsset(viewContext, transformationSystem, objectManagerChannel, enablePans, enableRotation, dict_node["name"] as String, assetKey, RenderableSource.SourceType.GLB, deserializeTransformation(dict_node["transformation"]))
                        .thenAccept { node ->
                            val anchorName: String? = dict_anchor?.get("name") as? String ?: dict_anchor?.get("cloudanchorid") as? String
                            val anchorType: Int? = dict_anchor?.get("type") as? Int
                            if (anchorName != null && anchorType != null) {
                                val anchorNode = arSceneView.scene.findByName(anchorName) as AnchorNode?
                                if (anchorNode != null) {
                                    anchorNode.addChild(node)
                                    completableFutureSuccess.complete(true)
                                } else {
                                    completableFutureSuccess.complete(false)
                                }
                            } else {
                                arSceneView.scene.addChild(node)
                                completableFutureSuccess.complete(true)
                            }
                            completableFutureSuccess.complete(false)
                        }.exceptionally { throwable ->
                            val mainHandler = Handler(viewContext.mainLooper)
                            val runnable = Runnable { sessionManagerChannel.invokeMethod("onError", listOf("Unable to load renderable from asset: ${dict_node["uri"]}")) }
                            mainHandler.post(runnable)
                            completableFutureSuccess.completeExceptionally(throwable)
                            null // return null because java expects void return (in java, void has no instance, whereas in Kotlin, this closure returns a Unit which has one instance)
                        }
                }

                else -> {
                    completableFutureSuccess.complete(false)
                }
            }
        } catch (e: java.lang.Exception) {
            completableFutureSuccess.completeExceptionally(e)
        }

        return completableFutureSuccess
    }

    private fun transformNode(name: String, transform: ArrayList<Double>) {
        val node = arSceneView.scene.findByName(name)
        node?.let {
            val transformTriple = deserializeMatrix4(transform)
            it.localScale = transformTriple.first
            it.localPosition = transformTriple.second
            it.localRotation = transformTriple.third
            //it.worldScale = transformTriple.first
            //it.worldPosition = transformTriple.second
            //it.worldRotation = transformTriple.third
        }
    }

    private fun onTap(hitTestResult: HitTestResult, motionEvent: MotionEvent?): Boolean {
        val frame = arSceneView.arFrame
        if (hitTestResult.node != null && motionEvent?.action == MotionEvent.ACTION_DOWN) {
            objectManagerChannel.invokeMethod("onNodeTap", listOf(hitTestResult.node?.name))
            return true
        }
        if (motionEvent != null && motionEvent.action == MotionEvent.ACTION_DOWN) {
            if (transformationSystem.selectedNode == null || (!enablePans && !enableRotation)) {
                val allHitResults = frame?.hitTest(motionEvent) ?: listOf<HitResult>()
                val planeAndPointHitResults =
                    allHitResults.filter { ((it.trackable is Plane) || (it.trackable is Point)) }
                val serializedPlaneAndPointHitResults: ArrayList<HashMap<String, Any>> =
                    ArrayList(planeAndPointHitResults.map { serializeHitResult(it) })
                sessionManagerChannel.invokeMethod(
                    "onPlaneOrPointTap",
                    serializedPlaneAndPointHitResults
                )
                return true
            } else {
                return false
            }

        }
        return false
    }

    private fun addPlaneAnchor(transform: ArrayList<Double>, name: String): Boolean {
        return try {
            val position = floatArrayOf(
                deserializeMatrix4(transform).second.x,
                deserializeMatrix4(transform).second.y,
                deserializeMatrix4(transform).second.z
            )
            val rotation = floatArrayOf(
                deserializeMatrix4(transform).third.x,
                deserializeMatrix4(transform).third.y,
                deserializeMatrix4(transform).third.z,
                deserializeMatrix4(transform).third.w
            )
            val anchor: Anchor = arSceneView.session!!.createAnchor(Pose(position, rotation))
            val anchorNode = AnchorNode(anchor)
            anchorNode.name = name
            anchorNode.setParent(arSceneView.scene)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun addGeospatialAnchor(
        latitude: Double,
        longitude: Double,
        altitude: Double,
        qx: Double,
        qy: Double,
        qz: Double,
        qw: Double
    ): Anchor? {
        Log.d(
            "GeoAnchor",
            "addGeospatialAnchor called with lat: $latitude, lon: $longitude, alt: $altitude, qx: $qx, qy: $qy, qz: $qz, qw: $qw"
        )
        return try {
            val earth = arSceneView.session?.earth
            if (earth?.trackingState != TrackingState.TRACKING) {
                Log.w("GeoAnchor", "Earth not tracking — cannot create anchor")
                return null
            }

            val cameraPose = earth.cameraGeospatialPose
            val currentAltitude = cameraPose.altitude

            Log.d("GeoAnchor", "Camera WGS84 Altitude: $currentAltitude")
            Log.d("GeoAnchor", "Requested Anchor Altitude: $altitude")
            Log.d("GeoAnchor", "Altitude Difference: ${altitude - currentAltitude}")

            earth.createAnchor(
                latitude,
                longitude,
                altitude,
                qx.toFloat(),
                qy.toFloat(),
                qz.toFloat(),
                qw.toFloat()
            )

        } catch (e: Exception) {
            Log.e("GeoAnchor", "Error adding geospatial anchor: ${e.message}", e)
            null
        }
    }

    private fun removeAnchor(name: String) {
        val anchorNode = arSceneView.scene.findByName(name) as AnchorNode?
        anchorNode?.let {
            // Remove corresponding anchor from tracking
            anchorNode.anchor?.detach()
            // Remove children, going through a copy because this changes the list
            for (node in anchorNode.children.toList()) {
                if (transformationSystem.selectedNode?.name == node.name) {
                    transformationSystem.selectNode(null)
                    keepNodeSelected = true
                }
                node.setParent(null)
            }
            // Remove anchor node
            anchorNode.setParent(null)
        }
    }

    private inner class cloudAnchorUploadedListener : CloudAnchorHandler.CloudAnchorListener {
        override fun onCloudTaskComplete(
            anchorName: String?,
            anchor: Anchor?,
            state: Anchor.CloudAnchorState,
            cloudAnchorId: String
        ) {
            val cloudState = state
            if (cloudState.isError) {
                Log.e(TAG, "Error uploading anchor, state $cloudState")
                sessionManagerChannel.invokeMethod(
                    "onError",
                    listOf("Error uploading anchor, state $cloudState")
                )
                return
            }
            // Swap old an new anchor of the respective AnchorNode
            val anchorNode = arSceneView.scene.findByName(anchorName) as AnchorNode?
            val oldAnchor = anchorNode?.anchor
            anchorNode?.anchor = anchor
            oldAnchor?.detach()

            val args = HashMap<String, String?>()
            args["name"] = anchorName
            args["cloudanchorid"] = cloudAnchorId
            anchorManagerChannel.invokeMethod("onCloudAnchorUploaded", args)
        }
    }

    // Replies to [result] whether the anchor could be downloaded
    private inner class cloudAnchorDownloadedListener(private val result: MethodChannel.Result) :
        CloudAnchorHandler.CloudAnchorListener {
        override fun onCloudTaskComplete(
            anchorName: String?,
            anchor: Anchor?,
            state: Anchor.CloudAnchorState,
            cloudAnchorId: String
        ) {
            val cloudState = state
            if (cloudState.isError) {
                Log.e(TAG, "Error downloading anchor, state $cloudState")
                sessionManagerChannel.invokeMethod(
                    "onError",
                    listOf("Error downloading anchor, state $cloudState")
                )
                result.success(false)
                return
            }
            //Log.d(TAG, "---------------- RESOLVING SUCCESSFUL ------------------")
            val newAnchorNode = AnchorNode(anchor)
            // Register new anchor on the Flutter side of the plugin

            Log.d(TAG, "setting name to anchor node " + cloudAnchorId)
            newAnchorNode.name = cloudAnchorId

            newAnchorNode.setParent(arSceneView.scene)

            val serializedAnchor = serializeAnchor(newAnchorNode, anchor, cloudAnchorId)
            result.success(true)

            Log.i(TAG, "Invoke method onAnchorDownloadSuccess")

            anchorManagerChannel.invokeMethod(
                "onAnchorDownloadSuccess",
                serializedAnchor,
                object : MethodChannel.Result {
                    override fun success(result: Any?) {
                        Log.d(TAG, "setting name to anchor node " + cloudAnchorId)
                        newAnchorNode.name = cloudAnchorId
                        newAnchorNode.setParent(arSceneView.scene)
                        Log.d(TAG, "---------------- REGISTERING ANCHOR SUCCESSFUL ------------------")
                    }

                    override fun error(
                        errorCode: String,
                        errorMessage: String?,
                        errorDetails: Any?
                    ) {
                        sessionManagerChannel.invokeMethod(
                            "onError",
                            listOf("Error while registering downloaded anchor at the AR Flutter plugin: $errorMessage")
                        )
                    }

                    override fun notImplemented() {
                        sessionManagerChannel.invokeMethod(
                            "onError",
                            listOf("Error while registering downloaded anchor at the AR Flutter plugin")
                        )
                    }
                })
        }
    }

}
