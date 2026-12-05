import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:wakelock_plus/wakelock_plus.dart';
import '../services/stream_service.dart';
import 'info_screen.dart';

class HomeScreen extends StatefulWidget {
  const HomeScreen({super.key});

  @override
  State<HomeScreen> createState() => _HomeScreenState();
}

class _HomeScreenState extends State<HomeScreen> {
  final _service = StreamService();

  StreamState _state  = StreamState.idle;
  StreamStats _stats  = const StreamStats();
  String _serverUrl   = '';

  // Config
  String _resolution      = '720p';
  int    _fps             = 15;
  int    _bitrate         = 1500000;
  bool   _adaptiveBitrate = true;
  bool   _useBackCamera   = true;
  int    _port            = 8554;
  String _streamPath      = 'camera1';
  bool   _secureLink      = false;
  String _username        = '';
  String _password        = '';

  final _portController       = TextEditingController(text: '8554');
  final _streamPathController = TextEditingController(text: 'camera1');
  final _usernameController   = TextEditingController();
  final _passwordController   = TextEditingController();
  List<String> _supportedResolutions = ['480p', '720p', '1080p'];

  static const _fpsOptions = [1, 5, 15, 20, 30];
  static const _bitrateOptions = [
    (label: '200 kbps', value: 200000),
    (label: '500 kbps', value: 500000),
    (label: '1 Mbps',   value: 1000000),
    (label: '1.5 Mbps', value: 1500000),
    (label: '2.5 Mbps', value: 2500000),
    (label: '4 Mbps',   value: 4000000),
    (label: '6 Mbps',   value: 6000000),
    (label: '8 Mbps',   value: 8000000),
    (label: '10 Mbps',  value: 10000000),
  ];

  late final StreamSubscription<StreamState>  _stateSub;
  late final StreamSubscription<StreamStats>  _statsSub;
  late final StreamSubscription<String>       _urlSub;
  late final StreamSubscription<(int, int, int)> _previewSizeSub;
  late final StreamSubscription<int>          _previewTextureSub;

  int?  _previewTextureId;
  bool  _previewActive = false;
  int?  _previewWidth;
  int?  _previewHeight;
  int?  _sensorOrientation;

  @override
  void initState() {
    super.initState();
    _stateSub = _service.stateStream.listen((s) => setState(() => _state = s));
    _statsSub = _service.statsStream.listen((s) => setState(() => _stats = s));
    _urlSub   = _service.serverUrlStream.listen(
        (url) => setState(() => _serverUrl = url));
    _previewSizeSub = _service.previewSizeStream.listen(
        (size) => setState(() {
          _previewWidth       = size.$1;
          _previewHeight      = size.$2;
          _sensorOrientation  = size.$3;
        }));
    _previewTextureSub = _service.previewTextureStream.listen((id) {
      setState(() { _previewTextureId = id; _previewActive = false; });
    });
    _loadSupportedResolutions();
    WidgetsBinding.instance.addPostFrameCallback((_) => _startPreview());
  }

  Future<void> _loadSupportedResolutions() async {
    final resolutions = await _service.getResolutions(useBackCamera: _useBackCamera);
    if (!mounted) return;
    setState(() {
      _supportedResolutions = resolutions;
      if (!resolutions.contains(_resolution)) {
        _resolution = resolutions.contains('720p') ? '720p' : resolutions.last;
      }
    });
  }

  Future<void> _startPreview() async {
    if (_previewActive || _isActive) return;
    try {
      final id = await _service.startPreview(
          useBackCamera: _useBackCamera, resolution: _resolution);
      if (mounted) setState(() { _previewTextureId = id; _previewActive = true; });
    } catch (_) {}
  }

  Future<void> _stopPreview() async {
    if (!_previewActive) return;
    await _service.stopPreview();
    if (mounted) setState(() {
      _previewTextureId  = null;
      _previewActive     = false;
      _previewWidth      = null;
      _previewHeight     = null;
      _sensorOrientation = null;
    });
  }

  @override
  void dispose() {
    _stateSub.cancel();
    _statsSub.cancel();
    _urlSub.cancel();
    _previewSizeSub.cancel();
    _previewTextureSub.cancel();
    _portController.dispose();
    _streamPathController.dispose();
    _usernameController.dispose();
    _passwordController.dispose();
    _service.dispose();
    WakelockPlus.disable();
    super.dispose();
  }

  bool get _isActive =>
      _state == StreamState.ready || _state == StreamState.streaming;

  Future<void> _switchCamera() async {
    final next = !_useBackCamera;
    setState(() => _useBackCamera = next);
    _loadSupportedResolutions();
    if (_previewActive) {
      await _stopPreview();
      await _startPreview();
    }
    if (_isActive) await _service.switchCamera(next);
  }

  Future<void> _toggleStream() async {
    if (_isActive) {
      await _service.stopStreaming();
      setState(() => _serverUrl = '');
      WakelockPlus.disable();
      await _startPreview();
    } else {
      // Stop the CameraX preview session so Camera2 can open the camera.
      // The streaming texture ID arrives via previewTextureStream event
      // (fired by Kotlin before the pipeline starts), so there's no black flash.
      await _stopPreview();
      final config = StreamConfig(
        resolution:      _resolution,
        bitrate:         _bitrate,
        fps:             _fps,
        adaptiveBitrate: _adaptiveBitrate,
        useBackCamera:   _useBackCamera,
        port:            _port,
        streamPath:      _streamPath,
        secureLink:      _secureLink,
        username:        _username,
        password:        _password,
      );
      try {
        WakelockPlus.enable();
        await _service.startStreaming(config);
      } catch (e) {
        WakelockPlus.disable();
        _showSnack(e.toString(), isError: true);
        await _startPreview();
      }
    }
  }

  void _copyUrl() {
    if (_serverUrl.isEmpty) return;
    Clipboard.setData(ClipboardData(text: _serverUrl));
    _showSnack('URL copied');
  }

  void _showSnack(String msg, {bool isError = false}) {
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(
      content: Text(msg),
      backgroundColor: isError ? Colors.redAccent : null,
      behavior: SnackBarBehavior.floating,
    ));
  }

  void _openSettings() {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      backgroundColor: const Color(0xFF12121F),
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(20)),
      ),
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setSheet) {
          void update(VoidCallback fn) {
            setState(fn);
            setSheet(() {});
          }

          return SafeArea(
            child: Padding(
              padding: const EdgeInsets.fromLTRB(20, 12, 20, 24),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  // Handle bar
                  Center(
                    child: Container(
                      width: 36, height: 4,
                      decoration: BoxDecoration(
                        color: Colors.white24,
                        borderRadius: BorderRadius.circular(2),
                      ),
                    ),
                  ),
                  const SizedBox(height: 16),
                  const Text('Settings',
                      style: TextStyle(
                          fontWeight: FontWeight.bold,
                          fontSize: 16,
                          color: Colors.white)),
                  const SizedBox(height: 20),

                  // Resolution
                  _SheetRow(
                    label: 'Resolution',
                    child: _SheetDropdown<String>(
                      value: _resolution,
                      enabled: !_isActive,
                      items: _supportedResolutions,
                      labelOf: (v) => v,
                      onChanged: (v) => update(() => _resolution = v),
                    ),
                  ),
                  const SizedBox(height: 12),

                  // FPS
                  _SheetRow(
                    label: 'FPS',
                    child: _SheetDropdown<int>(
                      value: _fps,
                      enabled: !_isActive,
                      items: _fpsOptions,
                      labelOf: (v) => '$v fps',
                      onChanged: (v) => update(() => _fps = v),
                    ),
                  ),
                  const SizedBox(height: 12),

                  // Bitrate
                  _SheetRow(
                    label: 'Bitrate',
                    child: _SheetDropdown<int>(
                      value: _bitrate,
                      items: _bitrateOptions.map((o) => o.value).toList(),
                      labelOf: (v) =>
                          _bitrateOptions.firstWhere((o) => o.value == v).label,
                      onChanged: (v) {
                        update(() => _bitrate = v);
                        if (_isActive) _service.updateBitrate(v);
                      },
                    ),
                  ),
                  const SizedBox(height: 12),

                  // Port
                  _SheetRow(
                    label: 'Port',
                    child: TextField(
                      controller: _portController,
                      enabled: !_isActive,
                      keyboardType: TextInputType.number,
                      inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                      style: const TextStyle(fontSize: 14, color: Colors.white),
                      decoration: InputDecoration(
                        filled: true,
                        fillColor: Colors.white.withValues(alpha: 0.07),
                        border: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(10),
                          borderSide: BorderSide.none,
                        ),
                        contentPadding: const EdgeInsets.symmetric(
                            horizontal: 12, vertical: 10),
                      ),
                      onChanged: (v) {
                        final p = int.tryParse(v);
                        if (p != null && p >= 1024 && p <= 65535) _port = p;
                      },
                    ),
                  ),
                  const SizedBox(height: 12),

                  // Stream path
                  _SheetRow(
                    label: 'Stream Path',
                    child: TextField(
                      controller: _streamPathController,
                      enabled: !_isActive,
                      style: const TextStyle(fontSize: 14, color: Colors.white),
                      decoration: InputDecoration(
                        filled: true,
                        fillColor: Colors.white.withValues(alpha: 0.07),
                        border: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(10),
                          borderSide: BorderSide.none,
                        ),
                        contentPadding: const EdgeInsets.symmetric(
                            horizontal: 12, vertical: 10),
                      ),
                      onChanged: (v) {
                        if (v.isNotEmpty) update(() => _streamPath = v.trim());
                      },
                    ),
                  ),
                  const SizedBox(height: 12),

                  // Username
                  _SheetRow(
                    label: 'Username',
                    child: TextField(
                      controller: _usernameController,
                      enabled: !_isActive,
                      style: const TextStyle(fontSize: 14, color: Colors.white),
                      decoration: InputDecoration(
                        hintText: 'optional',
                        hintStyle: const TextStyle(color: Colors.white30),
                        filled: true,
                        fillColor: Colors.white.withValues(alpha: 0.07),
                        border: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(10),
                          borderSide: BorderSide.none,
                        ),
                        contentPadding: const EdgeInsets.symmetric(
                            horizontal: 12, vertical: 10),
                      ),
                      onChanged: (v) => update(() => _username = v.trim()),
                    ),
                  ),
                  const SizedBox(height: 12),

                  // Password
                  _SheetRow(
                    label: 'Password',
                    child: TextField(
                      controller: _passwordController,
                      enabled: !_isActive,
                      obscureText: true,
                      style: const TextStyle(fontSize: 14, color: Colors.white),
                      decoration: InputDecoration(
                        hintText: 'optional',
                        hintStyle: const TextStyle(color: Colors.white30),
                        filled: true,
                        fillColor: Colors.white.withValues(alpha: 0.07),
                        border: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(10),
                          borderSide: BorderSide.none,
                        ),
                        contentPadding: const EdgeInsets.symmetric(
                            horizontal: 12, vertical: 10),
                      ),
                      onChanged: (v) => update(() => _password = v),
                    ),
                  ),
                  const SizedBox(height: 4),

                  // Adaptive bitrate
                  SwitchListTile(
                    contentPadding: EdgeInsets.zero,
                    title: const Text('Adaptive Bitrate',
                        style: TextStyle(fontSize: 13, color: Colors.white)),
                    subtitle: const Text(
                      'Auto-adjusts quality based on network conditions',
                      style: TextStyle(fontSize: 11, color: Colors.grey),
                    ),
                    value: _adaptiveBitrate,
                    onChanged: (v) => update(() => _adaptiveBitrate = v),
                  ),

                  // Secure Link
                  SwitchListTile(
                    contentPadding: EdgeInsets.zero,
                    title: const Text('Secure Link',
                        style: TextStyle(fontSize: 13, color: Colors.white)),
                    subtitle: const Text(
                      'Show the secret token in the stream URL',
                      style: TextStyle(fontSize: 11, color: Colors.grey),
                    ),
                    value: _secureLink,
                    onChanged: (v) => update(() => _secureLink = v),
                  ),

                  const SizedBox(height: 4),

                  // Security note (visible only when Secure Link is on)
                  if (_secureLink)
                    Container(
                      padding: const EdgeInsets.all(10),
                      decoration: BoxDecoration(
                        color: Colors.green.withValues(alpha: 0.1),
                        borderRadius: BorderRadius.circular(8),
                        border: Border.all(
                            color: Colors.green.withValues(alpha: 0.3)),
                      ),
                      child: const Row(
                        children: [
                          Icon(Icons.lock, size: 14, color: Colors.green),
                          SizedBox(width: 8),
                          Expanded(
                            child: Text(
                              'A unique secret token is added to the URL each '
                              'time the server starts — no ngrok needed.',
                              style: TextStyle(fontSize: 11, color: Colors.green),
                            ),
                          ),
                        ],
                      ),
                    ),
                ],
              ),
            ),
          );
        },
      ),
    );
  }

  /// Fills the screen with the camera frame at the correct aspect ratio.
  ///
  /// Flutter's Texture widget already applies the SurfaceTexture transform
  /// matrix, so the frame is displayed correctly oriented. We only need to
  /// tell FittedBox the post-rotation aspect ratio (portrait for 90°/270°
  /// sensor orientations) so it scales correctly without distortion.
  Widget _buildCameraPreview() {
    final int sensorOri = _sensorOrientation ?? 90;
    final bool swapDims = (sensorOri ~/ 90) % 2 == 1;
    final double frameW = (_previewWidth  ?? 1280).toDouble();
    final double frameH = (_previewHeight ?? 720).toDouble();

    return SizedBox.expand(
      child: FittedBox(
        fit: BoxFit.cover,
        child: SizedBox(
          width:  swapDims ? frameH : frameW,
          height: swapDims ? frameW : frameH,
          child: Texture(textureId: _previewTextureId!),
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final bool isStreaming = _state == StreamState.streaming;
    final bool isError     = _state == StreamState.error;
    final double topPad    = MediaQuery.of(context).padding.top;

    return Scaffold(
      backgroundColor: Colors.black,
      body: Stack(
        fit: StackFit.expand,
        children: [
          // ── Full-screen camera preview ──────────────────────────────
          _previewTextureId != null
              ? _buildCameraPreview()
              : const ColoredBox(color: Colors.black),

          // ── Top gradient ────────────────────────────────────────────
          Positioned(
            top: 0, left: 0, right: 0,
            height: 160,
            child: Container(
              decoration: const BoxDecoration(
                gradient: LinearGradient(
                  begin: Alignment.topCenter,
                  end: Alignment.bottomCenter,
                  colors: [Color(0xCC000000), Colors.transparent],
                ),
              ),
            ),
          ),

          // ── Bottom gradient ─────────────────────────────────────────
          Positioned(
            bottom: 0, left: 0, right: 0,
            height: 280,
            child: Container(
              decoration: const BoxDecoration(
                gradient: LinearGradient(
                  begin: Alignment.bottomCenter,
                  end: Alignment.topCenter,
                  colors: [Color(0xEE000000), Colors.transparent],
                ),
              ),
            ),
          ),

          // ── Corner guides ───────────────────────────────────────────
          Positioned(top: topPad + 72,  left: 20,
              child: const _CornerGuide(corner: _Corner.topLeft)),
          Positioned(top: topPad + 72,  right: 20,
              child: const _CornerGuide(corner: _Corner.topRight)),
          const Positioned(bottom: 240, left: 20,
              child: _CornerGuide(corner: _Corner.bottomLeft)),
          const Positioned(bottom: 240, right: 20,
              child: _CornerGuide(corner: _Corner.bottomRight)),

          // ── REC indicator ───────────────────────────────────────────
          if (isStreaming)
            Positioned(
              top: topPad + 12, left: 16,
              child: const _RecIndicator(),
            ),

          // ── FPS / bitrate badge (when streaming) ────────────────────
          if (_isActive)
            Positioned(
              top: topPad + 12, left: 0, right: 0,
              child: Center(
                child: Container(
                  padding: const EdgeInsets.symmetric(
                      horizontal: 10, vertical: 4),
                  decoration: BoxDecoration(
                    color: Colors.black54,
                    borderRadius: BorderRadius.circular(20),
                  ),
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Text('$_resolution  ${_fps}fps',
                          style: const TextStyle(
                              color: Colors.white70, fontSize: 11)),
                      if (_stats.bitrateKbps > 0) ...[
                        const SizedBox(width: 8),
                        Text('${_stats.bitrateKbps} kbps',
                            style: const TextStyle(
                                color: Colors.white70, fontSize: 11)),
                      ],
                    ],
                  ),
                ),
              ),
            ),

          // ── Viewer count badge ──────────────────────────────────────
          if (_stats.viewerCount > 0)
            Positioned(
              top: topPad + 46, left: 16,
              child: Container(
                padding: const EdgeInsets.symmetric(
                    horizontal: 8, vertical: 3),
                decoration: BoxDecoration(
                  color: Colors.green.withValues(alpha: 0.25),
                  borderRadius: BorderRadius.circular(12),
                  border: Border.all(
                      color: Colors.green.withValues(alpha: 0.6)),
                ),
                child: Row(children: [
                  const Icon(Icons.people, size: 11, color: Colors.green),
                  const SizedBox(width: 4),
                  Text(
                    '${_stats.viewerCount} '
                    'viewer${_stats.viewerCount == 1 ? '' : 's'}',
                    style: const TextStyle(
                        fontSize: 11, color: Colors.green),
                  ),
                ]),
              ),
            ),

          // ── Top-right controls ──────────────────────────────────────
          Positioned(
            top: topPad + 8, right: 8,
            child: Row(
              children: [
                _HudButton(
                  icon: _useBackCamera
                      ? Icons.camera_front
                      : Icons.camera_rear,
                  onTap: _switchCamera,
                ),
                const SizedBox(width: 4),
                _HudButton(icon: Icons.tune,         onTap: _openSettings),
                const SizedBox(width: 4),
                _HudButton(
                  icon: Icons.info_outline,
                  onTap: () => Navigator.push(context,
                      MaterialPageRoute(
                          builder: (_) => const InfoScreen())),
                ),
              ],
            ),
          ),

          // ── Bottom floating panel ────────────────────────────────────
          Positioned(
            bottom: 0, left: 0, right: 0,
            child: SafeArea(
              child: Padding(
                padding: const EdgeInsets.fromLTRB(16, 0, 16, 16),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    // Stream URL chip
                    if (_serverUrl.isNotEmpty) ...[
                      _buildUrlChip(),
                      const SizedBox(height: 12),
                    ] else if (_isActive) ...[
                      const Text(
                        'Starting server…',
                        style: TextStyle(
                            color: Colors.white54, fontSize: 12),
                      ),
                      const SizedBox(height: 12),
                    ],

                    // Start / Stop button
                    SizedBox(
                      width: double.infinity,
                      height: 56,
                      child: FilledButton(
                        onPressed: _toggleStream,
                        style: FilledButton.styleFrom(
                          backgroundColor: _isActive
                              ? Colors.redAccent
                              : isError
                                  ? Colors.orange
                                  : const Color(0xFF00E5FF),
                          foregroundColor:
                              _isActive ? Colors.white : Colors.black,
                          shape: RoundedRectangleBorder(
                              borderRadius: BorderRadius.circular(14)),
                        ),
                        child: Row(
                          mainAxisAlignment: MainAxisAlignment.center,
                          children: [
                            Icon(
                              _isActive
                                  ? Icons.stop_rounded
                                  : Icons.play_arrow_rounded,
                              size: 28,
                            ),
                            const SizedBox(width: 10),
                            Text(
                              _isActive
                                  ? 'Stop Server'
                                  : isError
                                      ? 'Retry'
                                      : 'Start Server',
                              style: const TextStyle(
                                  fontSize: 16,
                                  fontWeight: FontWeight.bold),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ),
        ],
      ),
    );
  }

  String get _displayUrl {
    if (_secureLink || _serverUrl.isEmpty) return _serverUrl;
    // Strip the _{8 hex chars} token from the end of the path
    return _serverUrl.replaceFirst(RegExp(r'_[a-f0-9]{8}$'), '');
  }

  Widget _buildUrlChip() {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
      decoration: BoxDecoration(
        color: Colors.black.withValues(alpha: 0.75),
        borderRadius: BorderRadius.circular(12),
        border: Border.all(
            color: const Color(0xFF00E5FF).withValues(alpha: 0.45)),
      ),
      child: Row(children: [
        const Icon(Icons.lock, size: 13, color: Color(0xFF00E5FF)),
        const SizedBox(width: 6),
        Expanded(
          child: Text(
            _displayUrl,
            style: const TextStyle(
                fontSize: 12,
                fontFamily: 'monospace',
                color: Color(0xFF00E5FF)),
            maxLines: 2,
            overflow: TextOverflow.ellipsis,
          ),
        ),
        const SizedBox(width: 6),
        GestureDetector(
          onTap: _copyUrl,
          child: const Icon(Icons.copy, size: 16, color: Color(0xFF00E5FF)),
        ),
      ]),
    );
  }
}

// ── Settings sheet helpers ────────────────────────────────────────────────────

class _SheetRow extends StatelessWidget {
  final String label;
  final Widget child;
  const _SheetRow({required this.label, required this.child});

  @override
  Widget build(BuildContext context) {
    return Row(children: [
      SizedBox(
        width: 90,
        child: Text(label,
            style: const TextStyle(fontSize: 12, color: Colors.grey)),
      ),
      Expanded(child: child),
    ]);
  }
}

class _SheetDropdown<T> extends StatelessWidget {
  final T value;
  final List<T> items;
  final String Function(T) labelOf;
  final ValueChanged<T> onChanged;
  final bool enabled;

  const _SheetDropdown({
    required this.value,
    required this.items,
    required this.labelOf,
    required this.onChanged,
    this.enabled = true,
  });

  @override
  Widget build(BuildContext context) {
    return DropdownButtonFormField<T>(
      initialValue: value,
      isExpanded: true,
      decoration: InputDecoration(
        filled: true,
        fillColor: Colors.white.withValues(alpha: 0.07),
        border: OutlineInputBorder(
          borderRadius: BorderRadius.circular(10),
          borderSide: BorderSide.none,
        ),
        contentPadding:
            const EdgeInsets.symmetric(horizontal: 14, vertical: 4),
      ),
      dropdownColor: const Color(0xFF1A1A2E),
      style: const TextStyle(fontSize: 14, color: Colors.white),
      icon: const Icon(Icons.expand_more, size: 20, color: Colors.grey),
      onChanged:
          enabled ? (v) { if (v != null) onChanged(v); } : null,
      items: items
          .map((item) => DropdownMenuItem<T>(
                value: item,
                child: Text(labelOf(item)),
              ))
          .toList(),
    );
  }
}

// ── HUD button ────────────────────────────────────────────────────────────────

class _HudButton extends StatelessWidget {
  final IconData icon;
  final VoidCallback onTap;
  const _HudButton({required this.icon, required this.onTap});

  @override
  Widget build(BuildContext context) {
    return GestureDetector(
      onTap: onTap,
      child: Container(
        width: 38, height: 38,
        decoration: BoxDecoration(
          color: Colors.black45,
          shape: BoxShape.circle,
        ),
        child: Icon(icon, color: Colors.white, size: 20),
      ),
    );
  }
}

// ── REC indicator ─────────────────────────────────────────────────────────────

class _RecIndicator extends StatefulWidget {
  const _RecIndicator();

  @override
  State<_RecIndicator> createState() => _RecIndicatorState();
}

class _RecIndicatorState extends State<_RecIndicator>
    with SingleTickerProviderStateMixin {
  late final AnimationController _ctrl;

  @override
  void initState() {
    super.initState();
    _ctrl = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 900),
    )..repeat(reverse: true);
  }

  @override
  void dispose() {
    _ctrl.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
      decoration: BoxDecoration(
        color: Colors.black54,
        borderRadius: BorderRadius.circular(6),
      ),
      child: Row(mainAxisSize: MainAxisSize.min, children: [
        FadeTransition(
          opacity: _ctrl,
          child: const Icon(Icons.circle, size: 8, color: Colors.red),
        ),
        const SizedBox(width: 5),
        const Text('REC',
            style: TextStyle(
                color: Colors.white,
                fontSize: 11,
                fontWeight: FontWeight.bold,
                letterSpacing: 1.2)),
      ]),
    );
  }
}

// ── Viewfinder corner guides ──────────────────────────────────────────────────

enum _Corner { topLeft, topRight, bottomLeft, bottomRight }

class _CornerGuide extends StatelessWidget {
  final _Corner corner;
  const _CornerGuide({required this.corner});

  @override
  Widget build(BuildContext context) {
    const size      = 24.0;
    const thickness = 2.5;
    const color     = Color(0xAAFFFFFF);

    final top  = corner == _Corner.topLeft  || corner == _Corner.topRight;
    final left = corner == _Corner.topLeft  || corner == _Corner.bottomLeft;

    return SizedBox(
      width: size, height: size,
      child: CustomPaint(
        painter: _CornerPainter(
            top: top, left: left, thickness: thickness, color: color),
      ),
    );
  }
}

class _CornerPainter extends CustomPainter {
  final bool top, left;
  final double thickness;
  final Color color;
  const _CornerPainter(
      {required this.top, required this.left,
       required this.thickness, required this.color});

  @override
  void paint(Canvas canvas, Size size) {
    final paint = Paint()
      ..color = color
      ..strokeWidth = thickness
      ..strokeCap = StrokeCap.square
      ..style = PaintingStyle.stroke;

    final x  = left ? 0.0 : size.width;
    final y  = top  ? 0.0 : size.height;
    final dx = left ? size.width  : -size.width;
    final dy = top  ? size.height : -size.height;

    canvas.drawLine(Offset(x, y), Offset(x + dx, y), paint);
    canvas.drawLine(Offset(x, y), Offset(x, y + dy), paint);
  }

  @override
  bool shouldRepaint(_CornerPainter old) => false;
}
