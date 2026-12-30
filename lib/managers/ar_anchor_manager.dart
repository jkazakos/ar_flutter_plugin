import 'package:ar_flutter_plugin/datatypes/anchor_types.dart';
import 'package:ar_flutter_plugin/models/ar_anchor.dart';
import 'package:flutter/services.dart';

// Type definitions to enforce a consistent use of the API
typedef AnchorUploadedHandler = void Function(ARAnchor arAnchor);
typedef AnchorDownloadedHandler =
    ARAnchor Function(Map<String, dynamic> serializedAnchor);

/// Handles all anchor-related functionality of an [ARView], including configuration and usage of collaborative sessions
class ARAnchorManager {
  /// Platform channel used for communication from and to [ARAnchorManager]
  late MethodChannel _channel;

  /// Debugging status flag. If true, all platform calls are printed. Defaults to false.
  final bool debug;

  /// Reference to all anchors that are being uploaded to the google cloud anchor API
  List<ARAnchor> pendingAnchors = [];

  /// Callback that is triggered once an anchor has successfully been uploaded to the google cloud anchor API
  AnchorUploadedHandler? onAnchorUploaded;

  /// Callback that is triggered once an anchor has successfully been downloaded from the google cloud anchor API and resolved within the current scene
  AnchorDownloadedHandler? onAnchorDownloaded;

  ARAnchorManager(int id, {this.debug = false}) {
    _channel = MethodChannel('aranchors_$id');
    _channel.setMethodCallHandler(_platformCallHandler);
    if (debug) {
      print("ARAnchorManager initialized");
    }
  }

  /// Stops listening to the platform, which would otherwise keep this manager in memory. [ARView] does this when it is removed
  void detach() => _channel.setMethodCallHandler(null);

  /// Activates collaborative AR mode (using Google Cloud Anchors)
  initGoogleCloudAnchorMode() async {
    _channel.invokeMethod<bool>('initGoogleCloudAnchorMode', {});
  }

  /// Activates collaborative AR mode (using Google Cloud Anchors)
  initGeoSpatialMode() async {
    _channel.invokeMethod<bool>('initGeospatialMode', {});
  }

  Future<dynamic> _platformCallHandler(MethodCall call) async {
    if (debug) {
      print('_platformCallHandler call ${call.method} ${call.arguments}');
    }
    try {
      switch (call.method) {
        case 'onError':
          print(call.arguments);
          break;
        case 'onCloudAnchorUploaded':
          final name = call.arguments["name"];
          final cloudanchorid = call.arguments["cloudanchorid"];
          if (debug) {
            print(
              "UPLOADED ANCHOR WITH ID: " + cloudanchorid + ", NAME: " + name,
            );
          }
          final currentAnchor = pendingAnchors
              .where((element) => element.name == name)
              .first;
          // Update anchor with cloud anchor ID
          (currentAnchor as ARPlaneAnchor).cloudanchorid = cloudanchorid;
          // Remove anchor from list of pending anchors
          pendingAnchors.remove(currentAnchor);
          // Notify callback
          if (onAnchorUploaded != null) {
            onAnchorUploaded!(currentAnchor);
          }
          break;
        case "onAnchorDownloadSuccess":
          if (debug) {
            print('ANCHOR DOWNLOADED');
          }
          final serializedAnchor = call.arguments;
          if (onAnchorDownloaded != null) {
            ARAnchor anchor = onAnchorDownloaded!(
              Map<String, dynamic>.from(serializedAnchor),
            );
            return anchor.name;
          } else {
            return serializedAnchor["name"];
          }
        default:
          if (debug) {
            print('Unimplemented method ${call.method} ');
          }
      }
    } catch (e) {
      print('Error caught: ' + e.toString());
    }
    return Future.value();
  }

  /// Add given anchor to the underlying AR scene
  Future<bool?> addAnchor(ARAnchor anchor) async {
    try {
      // Geospatial anchors reply with the serialized anchor, all others with a bool
      final response = await _channel.invokeMethod<Object>(
        'addAnchor',
        anchor.toJson(),
      );
      return response is Map ? true : response as bool?;
    } on PlatformException {
      return false;
    }
  }

  /// Places anchor in lat-lon-alt coordinates using GeoSpatial API
  Future<ARGeospatialAnchor> placeGeospatial(
    double? lat,
    double? lon,
    double? alt,
    String name,
    double qx,
    double qy,
    double qz,
    double qw,
  ) async {
    if (debug) {
      print(
        "Calling placeGeospatial with lat: $lat, lon: $lon, alt: $alt, name: $name, qx: $qx, qy: $qy, qz: $qz, qw: $qw",
      );
    }
    try {
      var result = await _channel.invokeMethod<Map>('addAnchor', {
        "type": AnchorType.geospatial.index,
        "latitude": lat,
        "longitude": lon,
        "altitude": alt,
        "name": name,
        "qx": qx,
        "qy": qy,
        "qz": qz,
        "qw": qw,
      });

      if (debug) {
        print("Raw result from native: $result");
      }

      var serializedAnchor = ARGeospatialAnchor.fromJson(result!);
      if (debug) {
        print('Successfully deserialized anchor: $serializedAnchor');
      }

      return serializedAnchor;
    } catch (e, stack) {
      print('Error caught: $e');
      print('Stack trace: $stack');
      rethrow;
    }
  }

  /// Remove given anchor and all its children from the AR Scene
  Future<void> removeAnchor(ARAnchor anchor) async {
    await _channel.invokeMethod<String>('removeAnchor', {'name': anchor.name});
  }

  /// Upload given anchor from the underlying AR scene to the Google Cloud Anchor API
  Future<bool?> uploadAnchor(ARAnchor anchor) async {
    try {
      final response = await _channel.invokeMethod<bool>(
        'uploadAnchor',
        anchor.toJson(),
      );
      pendingAnchors.add(anchor);
      return response;
    } on PlatformException {
      return false;
    }
  }

  /// Try to download anchor with the given ID from the Google Cloud Anchor API and add it to the scene
  ///
  /// Returns whether that succeeded. The platform keeps trying until it recognizes the surroundings of the anchor, so this may take long or never return
  Future<bool?> downloadAnchor(String cloudanchorid) async {
    if (debug) {
      print("TRYING TO DOWNLOAD ANCHOR WITH ID " + cloudanchorid);
    }

    return await _channel.invokeMethod<bool>('downloadAnchor', {
      "cloudanchorid": cloudanchorid,
    });
  }
}
