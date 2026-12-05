import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:url_launcher/url_launcher.dart';

const _privacyPolicyUrl = 'https://janarthan-j.github.io/edgecam/privacy.html';

class InfoScreen extends StatelessWidget {
  const InfoScreen({super.key});

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        backgroundColor: Colors.transparent,
        title: const Text('About EdgeCAM', style: TextStyle(fontWeight: FontWeight.bold)),
      ),
      body: ListView(
        padding: const EdgeInsets.all(20),
        children: [
          // App logo + name
          Center(
            child: Column(
              children: [
                Container(
                  width: 88,
                  height: 88,
                  decoration: BoxDecoration(
                    color: const Color(0xFF00E5FF).withValues(alpha: 0.12),
                    borderRadius: BorderRadius.circular(22),
                    border: Border.all(
                        color: const Color(0xFF00E5FF).withValues(alpha: 0.3),
                        width: 1.5),
                  ),
                  child: const Icon(Icons.wifi_tethering,
                      size: 44, color: Color(0xFF00E5FF)),
                ),
                const SizedBox(height: 14),
                const Text('EdgeCAM',
                    style: TextStyle(
                        fontSize: 26,
                        fontWeight: FontWeight.bold,
                        letterSpacing: 0.5)),
                const SizedBox(height: 4),
                const Text('RTSP IP Camera Streamer',
                    style: TextStyle(fontSize: 13, color: Colors.grey)),
                const SizedBox(height: 4),
                Container(
                  padding:
                      const EdgeInsets.symmetric(horizontal: 10, vertical: 3),
                  decoration: BoxDecoration(
                    color: const Color(0xFF00E5FF).withValues(alpha: 0.1),
                    borderRadius: BorderRadius.circular(20),
                  ),
                  child: const Text('v1.0.0',
                      style: TextStyle(
                          fontSize: 11, color: Color(0xFF00E5FF))),
                ),
              ],
            ),
          ),

          const SizedBox(height: 32),

          // Creator card
          _SectionCard(
            title: 'Creator',
            children: [
              _InfoTile(
                icon: Icons.person,
                label: 'Name',
                value: 'Janarthan',
              ),
              _InfoTile(
                icon: Icons.business,
                label: 'Company',
                value: 'DotHunters',
              ),
              _InfoTile(
                icon: Icons.code,
                label: 'GitHub',
                value: 'github.com/janarthan-j',
                onTap: () => _copyToClipboard(
                    context, 'https://github.com/janarthan-j'),
                trailing: const Icon(Icons.copy, size: 15, color: Colors.grey),
              ),
            ],
          ),

          const SizedBox(height: 16),

          // How to use card
          _SectionCard(
            title: 'How to Use',
            children: [
              _StepTile(step: '1', text: 'Connect your phone to a Wi-Fi network.'),
              _StepTile(step: '2', text: 'Configure resolution, FPS and bitrate.'),
              _StepTile(step: '3', text: 'Tap Start Server — a stream URL appears.'),
              _StepTile(step: '4',
                  text: 'Open the URL in VLC, ffplay, or any RTSP player on the same network.'),
              _StepTile(step: '5',
                  text: 'The URL includes a unique secret token — share it to allow remote viewers over the internet.'),
            ],
          ),

          const SizedBox(height: 16),

          // Stream info card
          _SectionCard(
            title: 'Stream Details',
            children: [
              _InfoTile(icon: Icons.videocam, label: 'Codec',   value: 'H.264 (AVC)'),
              _InfoTile(icon: Icons.stream,   label: 'Protocol', value: 'RTSP / RTP'),
              _InfoTile(icon: Icons.devices,  label: 'Viewers',  value: 'VLC, ffplay, NVR, OBS'),
              _InfoTile(icon: Icons.network_check, label: 'Transport', value: 'TCP interleaved & UDP'),
            ],
          ),

          const SizedBox(height: 16),

          // Legal card
          _SectionCard(
            title: 'Legal',
            children: [
              _InfoTile(
                icon: Icons.privacy_tip,
                label: 'Privacy',
                value: 'Privacy Policy',
                onTap: () => _openPrivacyPolicy(context),
                trailing:
                    const Icon(Icons.open_in_new, size: 15, color: Colors.grey),
              ),
            ],
          ),

          const SizedBox(height: 32),

          Center(
            child: Text(
              '© ${DateTime.now().year} DotHunters · All rights reserved',
              style: const TextStyle(fontSize: 11, color: Colors.grey),
              textAlign: TextAlign.center,
            ),
          ),
          const SizedBox(height: 16),
        ],
      ),
    );
  }

  Future<void> _openPrivacyPolicy(BuildContext context) async {
    final messenger = ScaffoldMessenger.of(context);
    final ok = await launchUrl(
      Uri.parse(_privacyPolicyUrl),
      mode: LaunchMode.externalApplication,
    );
    if (!ok) {
      messenger.showSnackBar(const SnackBar(
        content: Text('Could not open privacy policy'),
        behavior: SnackBarBehavior.floating,
      ));
    }
  }

  void _copyToClipboard(BuildContext context, String text) {
    Clipboard.setData(ClipboardData(text: text));
    ScaffoldMessenger.of(context).showSnackBar(const SnackBar(
      content: Text('GitHub URL copied'),
      behavior: SnackBarBehavior.floating,
    ));
  }
}

class _SectionCard extends StatelessWidget {
  final String title;
  final List<Widget> children;
  const _SectionCard({required this.title, required this.children});

  @override
  Widget build(BuildContext context) {
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(title,
                style: const TextStyle(
                    fontWeight: FontWeight.bold,
                    fontSize: 13,
                    color: Colors.grey)),
            const SizedBox(height: 12),
            ...children,
          ],
        ),
      ),
    );
  }
}

class _InfoTile extends StatelessWidget {
  final IconData icon;
  final String label;
  final String value;
  final VoidCallback? onTap;
  final Widget? trailing;
  const _InfoTile({
    required this.icon,
    required this.label,
    required this.value,
    this.onTap,
    this.trailing,
  });

  @override
  Widget build(BuildContext context) {
    return InkWell(
      onTap: onTap,
      borderRadius: BorderRadius.circular(8),
      child: Padding(
        padding: const EdgeInsets.symmetric(vertical: 8),
        child: Row(children: [
          Icon(icon, size: 16, color: const Color(0xFF00E5FF)),
          const SizedBox(width: 10),
          SizedBox(
            width: 72,
            child: Text(label,
                style: const TextStyle(fontSize: 12, color: Colors.grey)),
          ),
          Expanded(
            child: Text(value,
                style: const TextStyle(fontSize: 13)),
          ),
          if (trailing != null) trailing!,
        ]),
      ),
    );
  }
}

class _StepTile extends StatelessWidget {
  final String step;
  final String text;
  const _StepTile({required this.step, required this.text});

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 6),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Container(
            width: 22,
            height: 22,
            decoration: BoxDecoration(
              color: const Color(0xFF00E5FF).withValues(alpha: 0.15),
              shape: BoxShape.circle,
            ),
            child: Center(
              child: Text(step,
                  style: const TextStyle(
                      fontSize: 11,
                      color: Color(0xFF00E5FF),
                      fontWeight: FontWeight.bold)),
            ),
          ),
          const SizedBox(width: 10),
          Expanded(
            child: Text(text,
                style: const TextStyle(fontSize: 13, height: 1.4)),
          ),
        ],
      ),
    );
  }
}
