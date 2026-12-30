import 'dart:async';

import 'package:ar_flutter_plugin/ar_flutter_plugin.dart';
import 'package:ar_flutter_plugin/managers/ar_anchor_manager.dart';
import 'package:ar_flutter_plugin/managers/ar_object_manager.dart';
import 'package:ar_flutter_plugin/managers/ar_session_manager.dart';
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

const _permissions = MethodChannel('flutter.baseflow.com/permissions/methods');
const _camera = 1;
const _denied = 0;
const _granted = 1;

void main() {
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;

  /// The reply to the camera permission request
  late Completer<Map<int, int>> permission;

  /// The id of the last platform view
  late int viewId;

  setUp(() {
    messenger.setMockMethodCallHandler(_permissions, (_) => permission.future);
    messenger.setMockMethodCallHandler(SystemChannels.platform_views, (
      call,
    ) async {
      switch (call.method) {
        case 'create':
          viewId = call.arguments['id'] as int;
          return 0;
        case 'resize':
          return {
            'width': call.arguments['width'],
            'height': call.arguments['height'],
          };
      }
      return null;
    });
  });

  tearDown(() {
    messenger.setMockMethodCallHandler(_permissions, null);
    messenger.setMockMethodCallHandler(SystemChannels.platform_views, null);
  });

  /// Shows an [ARView] and returns its managers, once there are any
  Future<List<(ARSessionManager, ARObjectManager, ARAnchorManager)>> show(
    WidgetTester tester,
  ) async {
    permission = Completer();
    final managers = <(ARSessionManager, ARObjectManager, ARAnchorManager)>[];
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: ARView(
            onARViewCreated: (session, objects, anchors, _) =>
                managers.add((session, objects, anchors)),
          ),
        ),
      ),
    );
    return managers;
  }

  /// Calls [method] on a manager like the platform does. Returns whether anything listens
  Future<bool> callFromPlatform(
    String channel,
    String method,
    Object? arguments,
  ) async {
    var isHandled = false;
    unawaited(
      messenger.handlePlatformMessage(
        channel,
        const StandardMethodCodec().encodeMethodCall(
          MethodCall(method, arguments),
        ),
        (reply) => isHandled = reply != null,
      ),
    );
    await Future<void>.delayed(Duration.zero);
    return isHandled;
  }

  testWidgets('asks for the camera permission only when it is denied', (
    tester,
  ) async {
    await show(tester);
    expect(find.byType(ElevatedButton), findsNothing);

    permission.complete({_camera: _denied});
    await tester.pumpAndSettle();
    expect(find.byType(ElevatedButton), findsOneWidget);
  });

  testWidgets('can be removed before the permission reply arrives', (
    tester,
  ) async {
    await show(tester);
    await tester.pumpWidget(const SizedBox());

    permission.complete({_camera: _granted});
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
  });

  testWidgets('lets go of its managers when it is removed', (tester) async {
    final managers = await show(tester);
    permission.complete({_camera: _granted});
    await tester.pumpAndSettle();
    expect(managers, hasLength(1));

    final taps = <String>[];
    managers.single.$2.onNodeTap = taps.addAll;
    final channels = {
      'arsession_$viewId': ('unknown', null),
      'arobjects_$viewId': ('onNodeTap', ['node']),
      'aranchors_$viewId': ('unknown', null),
    };
    Future<List<bool>> callAll() async => [
      for (final MapEntry(:key, value: (method, arguments)) in channels.entries)
        await callFromPlatform(key, method, arguments),
    ];

    expect(await tester.runAsync(callAll), [true, true, true]);
    expect(taps, ['node']);

    await tester.pumpWidget(const SizedBox());
    expect(await tester.runAsync(callAll), [false, false, false]);
    expect(taps, ['node']);
  });
}
