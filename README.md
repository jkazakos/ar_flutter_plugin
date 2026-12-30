# ar_flutter_plugin

Flutter Plugin for (collaborative) Augmented Reality - Supports ARKit for iOS and ARCore for Android devices.

This is a fork of [CariusLars/ar_flutter_plugin](https://github.com/CariusLars/ar_flutter_plugin) that adds geospatial anchors, GLB models from the Flutter asset folder, and other fixes. See the [changelog](CHANGELOG.md) for details.

Many thanks to Oleksandr Leuschenko for the [arkit_flutter_plugin](https://github.com/olexale/arkit_flutter_plugin) and to Gian Marco Di Francesco for the [arcore_flutter_plugin](https://github.com/giandifra/arcore_flutter_plugin) which both served as a great basis and starting point for this project.

## Getting Started

### Installing

This fork is not published on pub.dev, where `ar_flutter_plugin` is the original package. Add it to your `pubspec.yaml` file from GitHub (and run `flutter pub get`):

```yaml
dependencies:
  ar_flutter_plugin:
    git:
      url: https://github.com/jkazakos/ar_flutter_plugin.git
```

### Importing

Add this to your code:

```dart
import 'package:ar_flutter_plugin/ar_flutter_plugin.dart';
```

If you have problems with permissions on iOS (e.g. with the camera view not showing up even though camera access is allowed), add this to the `podfile` of your app's `ios` directory:

```pod
  post_install do |installer|
    installer.pods_project.targets.each do |target|
      flutter_additional_ios_build_settings(target)
      target.build_configurations.each do |config|
        # Additional configuration options could already be set here

        # BEGINNING OF WHAT YOU SHOULD ADD
        config.build_settings['GCC_PREPROCESSOR_DEFINITIONS'] ||= [
          '$(inherited)',

          ## dart: PermissionGroup.camera
          'PERMISSION_CAMERA=1',

          ## dart: PermissionGroup.photos
          'PERMISSION_PHOTOS=1',

          ## dart: [PermissionGroup.location, PermissionGroup.locationAlways, PermissionGroup.locationWhenInUse]
          'PERMISSION_LOCATION=1',

          ## dart: PermissionGroup.sensors
          'PERMISSION_SENSORS=1',

          ## dart: PermissionGroup.bluetooth
          'PERMISSION_BLUETOOTH=1',

          # add additional permission groups if required
        ]
        # END OF WHAT YOU SHOULD ADD
      end
    end
  end
```

## Usage

This page places a model wherever the user taps on a detected plane:

```dart
import 'package:ar_flutter_plugin/ar_flutter_plugin.dart';
import 'package:ar_flutter_plugin/datatypes/config_planedetection.dart';
import 'package:ar_flutter_plugin/datatypes/hittest_result_types.dart';
import 'package:ar_flutter_plugin/datatypes/node_types.dart';
import 'package:ar_flutter_plugin/managers/ar_anchor_manager.dart';
import 'package:ar_flutter_plugin/managers/ar_location_manager.dart';
import 'package:ar_flutter_plugin/managers/ar_object_manager.dart';
import 'package:ar_flutter_plugin/managers/ar_session_manager.dart';
import 'package:ar_flutter_plugin/models/ar_anchor.dart';
import 'package:ar_flutter_plugin/models/ar_hittest_result.dart';
import 'package:ar_flutter_plugin/models/ar_node.dart';
import 'package:flutter/widgets.dart';

class ArPage extends StatefulWidget {
  const ArPage({super.key});

  @override
  State<ArPage> createState() => _ArPageState();
}

class _ArPageState extends State<ArPage> {
  ARSessionManager? _session;
  late ARObjectManager _objects;
  late ARAnchorManager _anchors;

  @override
  void dispose() {
    _session?.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => ARView(
    onARViewCreated: _onARViewCreated,
    planeDetectionConfig: PlaneDetectionConfig.horizontalAndVertical,
  );

  void _onARViewCreated(
    ARSessionManager session,
    ARObjectManager objects,
    ARAnchorManager anchors,
    ARLocationManager location,
  ) {
    _session = session;
    _objects = objects;
    _anchors = anchors;

    session.onPlaneOrPointTap = _onTap;
    session.onInitialize();
    objects.onInitialize();
  }

  Future<void> _onTap(List<ARHitTestResult> hits) async {
    final planes = hits.where((hit) => hit.type == ARHitTestResultType.plane);
    if (planes.isEmpty) return;

    final anchor = ARPlaneAnchor(transformation: planes.first.worldTransform);
    if (await _anchors.addAnchor(anchor) != true) return;

    // The model must be listed in the assets of your pubspec.yaml
    final node = ARNode(type: NodeType.localGLB, uri: 'assets/model.glb');
    await _objects.addNode(node, anchor: anchor);
  }
}
```

[`NodeType`](lib/datatypes/node_types.dart) lists the other places a model can be loaded from.

### Geospatial anchors

Geospatial anchors use the [ARCore Geospatial API](https://developers.google.com/ar/develop/geospatial), which needs a Google Cloud project with the ARCore API enabled and access to the device's location:

- **Android:** authorize your app as described in [Google's guide](https://developers.google.com/ar/develop/authorization?platform=java)
- **iOS:** add a `.env` file with your API key as `GOOGLE_MAPS_KEY=...` to the assets of your `pubspec.yaml`

Call `initGeoSpatialMode` after `onInitialize`, then place the anchor and attach a node to it:

```dart
await _anchors.initGeoSpatialMode();

// Latitude, longitude, altitude, name and rotation (quaternion x, y, z, w)
final anchor = await _anchors.placeGeospatial(
  latitude, longitude, altitude, 'my-anchor', 0, 0, 0, 1,
);
await _objects.addNode(node, anchor: anchor);
```

`placeGeospatial` throws a `PlatformException` with the code `EARTH_NOT_TRACKING` until the device has found its position, so try again after a moment.

### Cloud anchors

Cloud anchors share a position between devices. See [Getting Started with Cloud Anchors](cloudAnchorSetup.md) for the setup, then use `initGoogleCloudAnchorMode`, `uploadAnchor` and `downloadAnchor` of `ARAnchorManager`.

## Architecture

<p align="center">
  <img src="AR_Plugin_Architecture_highlevel.svg" alt="The app uses the ARView widget and the AR managers, which talk to ARCore and Sceneform on Android and to ARKit and SceneKit on iOS" width="500">
</p>

## Contributing

Contributions to this fork are very welcome. To contribute code and discuss ideas, [create a pull request](https://github.com/jkazakos/ar_flutter_plugin/pulls) or [open an issue](https://github.com/jkazakos/ar_flutter_plugin/issues/new).
