import 'package:flutter/material.dart';
import '../services/stream_service.dart';

class StatsDisplay extends StatelessWidget {
  final StreamStats stats;
  final StreamState state;

  const StatsDisplay({super.key, required this.stats, required this.state});

  @override
  Widget build(BuildContext context) {
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                _StatusDot(state: state),
                const SizedBox(width: 8),
                Text(
                  _stateLabel(state),
                  style: TextStyle(
                    fontWeight: FontWeight.bold,
                    fontSize: 14,
                    color: _stateColor(state),
                  ),
                ),
              ],
            ),
            if (state == StreamState.streaming) ...[
              const SizedBox(height: 16),
              Row(
                children: [
                  _StatTile(
                    icon: Icons.speed,
                    label: 'FPS',
                    value: stats.fps.toStringAsFixed(1),
                    unit: 'fps',
                  ),
                  const SizedBox(width: 12),
                  _StatTile(
                    icon: Icons.network_cell,
                    label: 'Bitrate',
                    value: stats.bitrateKbps >= 1000
                        ? (stats.bitrateKbps / 1000).toStringAsFixed(1)
                        : stats.bitrateKbps.toString(),
                    unit: stats.bitrateKbps >= 1000 ? 'Mbps' : 'kbps',
                  ),
                  const SizedBox(width: 12),
                  _StatTile(
                    icon: Icons.people,
                    label: 'Viewers',
                    value: stats.viewerCount.toString(),
                    unit: 'connected',
                    valueColor: stats.viewerCount > 0 ? Colors.greenAccent : null,
                  ),
                ],
              ),
            ],
          ],
        ),
      ),
    );
  }

  String _stateLabel(StreamState s) {
    switch (s) {
      case StreamState.idle:      return 'Idle';
      case StreamState.ready:     return 'Server Ready';
      case StreamState.streaming: return 'Live';
      case StreamState.error:     return 'Error';
    }
  }

  Color _stateColor(StreamState s) {
    switch (s) {
      case StreamState.idle:      return Colors.grey;
      case StreamState.ready:     return Colors.amber;
      case StreamState.streaming: return Colors.greenAccent;
      case StreamState.error:     return Colors.redAccent;
    }
  }
}

class _StatusDot extends StatefulWidget {
  final StreamState state;
  const _StatusDot({required this.state});

  @override
  State<_StatusDot> createState() => _StatusDotState();
}

class _StatusDotState extends State<_StatusDot>
    with SingleTickerProviderStateMixin {
  late AnimationController _ctrl;
  late Animation<double> _anim;

  @override
  void initState() {
    super.initState();
    _ctrl = AnimationController(
        vsync: this, duration: const Duration(milliseconds: 900));
    _anim = Tween<double>(begin: 0.3, end: 1.0).animate(
      CurvedAnimation(parent: _ctrl, curve: Curves.easeInOut),
    );
    _ctrl.repeat(reverse: true);
  }

  @override
  void dispose() {
    _ctrl.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final pulse = widget.state == StreamState.streaming ||
        widget.state == StreamState.ready;

    Color color;
    switch (widget.state) {
      case StreamState.streaming: color = Colors.greenAccent; break;
      case StreamState.ready:     color = Colors.amber; break;
      case StreamState.error:     color = Colors.redAccent; break;
      default:                    color = Colors.grey;
    }

    if (!pulse) {
      return Container(
        width: 10, height: 10,
        decoration: BoxDecoration(color: color, shape: BoxShape.circle),
      );
    }

    return FadeTransition(
      opacity: _anim,
      child: Container(
        width: 10, height: 10,
        decoration: BoxDecoration(
          color: color,
          shape: BoxShape.circle,
          boxShadow: [BoxShadow(color: color.withValues(alpha: 0.6), blurRadius: 6)],
        ),
      ),
    );
  }
}

class _StatTile extends StatelessWidget {
  final IconData icon;
  final String label;
  final String value;
  final String unit;
  final Color? valueColor;

  const _StatTile({
    required this.icon,
    required this.label,
    required this.value,
    required this.unit,
    this.valueColor,
  });

  @override
  Widget build(BuildContext context) {
    return Expanded(
      child: Container(
        padding: const EdgeInsets.symmetric(vertical: 10, horizontal: 12),
        decoration: BoxDecoration(
          color: Colors.white.withValues(alpha: 0.05),
          borderRadius: BorderRadius.circular(10),
        ),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(children: [
              Icon(icon, size: 12, color: Colors.grey),
              const SizedBox(width: 4),
              Text(label,
                  style: const TextStyle(fontSize: 10, color: Colors.grey)),
            ]),
            const SizedBox(height: 4),
            Text(
              value,
              style: TextStyle(
                fontSize: 22,
                fontWeight: FontWeight.bold,
                color: valueColor ?? Colors.white,
              ),
            ),
            Text(unit, style: const TextStyle(fontSize: 10, color: Colors.grey)),
          ],
        ),
      ),
    );
  }
}
