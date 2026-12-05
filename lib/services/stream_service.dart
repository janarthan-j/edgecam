import 'dart:async';
import 'package:flutter/services.dart';

/// Streaming state exposed to the UI.
enum StreamState { idle, ready, streaming, error }

class StreamStats {
  final double fps;
  final int bitrateKbps;
  final int droppedFrames;
  final int viewerCount;

  const StreamStats({
    this.fps = 0,
    this.bitrateKbps = 0,
    this.droppedFrames = 0,
    this.viewerCount = 0,
  });
}

class StreamConfig {
  final String resolution; // '480p' | '720p' | '1080p'
  final int bitrate;       // bps
  final int fps;
  final bool adaptiveBitrate;
  final bool useBackCamera;
  final int port;
  final String streamPath;
  final bool secureLink;
  final String username;
  final String password;
  const StreamConfig({
    this.resolution = '720p',
    this.bitrate = 1500000,
    this.fps = 25,
    this.adaptiveBitrate = true,
    this.useBackCamera = true,
    this.port = 8554,
    this.streamPath = 'camera1',
    this.secureLink = false,
    this.username = '',
    this.password = '',
  });

  Map<String, dynamic> toMap() => {
        'resolution': resolution,
        'bitrate': bitrate,
        'fps': fps,
        'adaptiveBitrate': adaptiveBitrate,
        'useBackCamera': useBackCamera,
        'port': port,
        'streamPath': streamPath,
        'secureLink': secureLink,
        'username': username,
        'password': password,
      };
}

class StreamService {
  static const _channel = MethodChannel('com.streamapp.mobile/streaming');
  static const _eventChannel =
      EventChannel('com.streamapp.mobile/streaming_events');

  final _stateController       = StreamController<StreamState>.broadcast();
  final _statsController       = StreamController<StreamStats>.broadcast();
  final _serverUrlController   = StreamController<String>.broadcast();
  final _viewerCountController   = StreamController<int>.broadcast();
  final _previewSizeController   = StreamController<(int, int, int)>.broadcast();
  final _previewTextureController = StreamController<int>.broadcast();

  Stream<StreamState>  get stateStream          => _stateController.stream;
  Stream<StreamStats>  get statsStream          => _statsController.stream;
  Stream<String>       get serverUrlStream      => _serverUrlController.stream;
  Stream<int>          get viewerCountStream    => _viewerCountController.stream;
  /// Fires (width, height, sensorOrientation) when the camera reports its actual frame size.
  Stream<(int, int, int)> get previewSizeStream => _previewSizeController.stream;
  /// Fires the Flutter texture ID to display during streaming.
  Stream<int>          get previewTextureStream => _previewTextureController.stream;

  StreamState _state = StreamState.idle;
  StreamState get state => _state;

  StreamStats _stats = const StreamStats();
  StreamStats get stats => _stats;

  StreamService() {
    _eventChannel.receiveBroadcastStream().listen(_onEvent, onError: _onError);
  }

  void _onEvent(dynamic event) {
    if (event is! Map) return;
    final type = event['type'] as String?;

    switch (type) {
      case 'state':
        final raw = event['value'] as String? ?? 'idle';
        _state = _parseState(raw);
        _stateController.add(_state);

      case 'stats':
        _stats = StreamStats(
          fps:           (event['fps'] as num?)?.toDouble() ?? 0,
          bitrateKbps:   (event['bitrateKbps'] as num?)?.toInt() ?? 0,
          droppedFrames: (event['droppedFrames'] as num?)?.toInt() ?? 0,
          viewerCount:   _stats.viewerCount,
        );
        _statsController.add(_stats);

      case 'previewTextureId':
        final texId = (event['id'] as num?)?.toInt();
        if (texId != null) _previewTextureController.add(texId);

      case 'previewSize':
        final w   = (event['width']             as num?)?.toInt() ?? 0;
        final h   = (event['height']            as num?)?.toInt() ?? 0;
        final ori = (event['sensorOrientation'] as num?)?.toInt() ?? 90;
        if (w > 0 && h > 0) _previewSizeController.add((w, h, ori));

      case 'serverUrl':
        final url = event['url'] as String? ?? '';
        if (url.isNotEmpty) _serverUrlController.add(url);

      case 'viewerCount':
        final count = (event['count'] as num?)?.toInt() ?? 0;
        _stats = StreamStats(
          fps:           _stats.fps,
          bitrateKbps:   _stats.bitrateKbps,
          droppedFrames: _stats.droppedFrames,
          viewerCount:   count,
        );
        _statsController.add(_stats);
        _viewerCountController.add(count);

      case 'error':
        _state = StreamState.error;
        _stateController.add(_state);
    }
  }

  void _onError(dynamic error) {
    _state = StreamState.error;
    _stateController.add(_state);
  }

  StreamState _parseState(String raw) {
    switch (raw) {
      case 'ready':     return StreamState.ready;
      case 'streaming': return StreamState.streaming;
      case 'error':     return StreamState.error;
      default:          return StreamState.idle;
    }
  }

  Future<void> startStreaming(StreamConfig config) async {
    try {
      await _channel.invokeMethod('startStreaming', config.toMap());
    } on PlatformException catch (e) {
      _state = StreamState.error;
      _stateController.add(_state);
      throw Exception('Failed to start: ${e.message}');
    }
  }

  Future<void> stopStreaming() async {
    try {
      await _channel.invokeMethod('stopStreaming');
    } finally {
      _state = StreamState.idle;
      _stats = const StreamStats();
      _stateController.add(_state);
      _statsController.add(_stats);
    }
  }

  Future<List<String>> getResolutions({bool useBackCamera = true}) async {
    final list = await _channel.invokeListMethod<String>(
      'getResolutions', {'useBackCamera': useBackCamera},
    );
    return list ?? ['480p', '720p', '1080p'];
  }

  Future<void> updateBitrate(int bps) async {
    await _channel.invokeMethod('updateBitrate', {'bitrate': bps});
  }

  Future<void> updateFps(int fps) async {
    await _channel.invokeMethod('updateFps', {'fps': fps});
  }

  /// Opens a camera preview surface and returns the Flutter texture ID.
  Future<int> startPreview({
    required bool useBackCamera,
    required String resolution,
  }) async {
    final id = await _channel.invokeMethod<int>('startPreview', {
      'useBackCamera': useBackCamera,
      'resolution': resolution,
    });
    return id!;
  }

  Future<void> stopPreview() async {
    await _channel.invokeMethod('stopPreview');
  }

  /// Restart the active pipeline with a different camera facing.
  Future<void> switchCamera(bool useBackCamera) async {
    await _channel.invokeMethod('switchCamera', {'useBackCamera': useBackCamera});
  }

  void dispose() {
    _stateController.close();
    _statsController.close();
    _serverUrlController.close();
    _viewerCountController.close();
    _previewSizeController.close();
    _previewTextureController.close();
  }
}
