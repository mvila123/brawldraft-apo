import 'dart:convert';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_tts/flutter_tts.dart';
import 'package:http/http.dart' as http;
import 'package:shared_preferences/shared_preferences.dart';

const kMetaUrl = 'https://mvila123.github.io/brawldraft-meta/meta.json';
// Proxy de RoyaleAPI para la API oficial de Brawl Stars (tu API key debe tener la IP del proxy permitida)
const kProxy = 'https://bsproxy.royaleapi.dev/v1';
const kGold = Color(0xFFF5C542);
const _chan = MethodChannel('bd/native');

void main() => runApp(const BrawlDraftApp());

class BrawlDraftApp extends StatelessWidget {
  const BrawlDraftApp({super.key});
  @override
  Widget build(BuildContext context) => MaterialApp(
        title: 'BrawlDraft AI',
        debugShowCheckedModeBanner: false,
        theme: ThemeData(
          useMaterial3: true,
          colorScheme: const ColorScheme.dark(primary: kGold, onPrimary: Color(0xFF3A2B00)),
          scaffoldBackgroundColor: const Color(0xFF14110B),
        ),
        home: const HomePage(),
      );
}

class HomePage extends StatefulWidget {
  const HomePage({super.key});
  @override
  State<HomePage> createState() => _HomePageState();
}

class _HomePageState extends State<HomePage> {
  late SharedPreferences _p;
  final _tts = FlutterTts();
  final _tagCtl = TextEditingController(), _keyCtl = TextEditingController();
  String tag = '', apiKey = '', playerName = '';
  bool voice = false, busyMeta = false, busyPlayer = false, editing = false;
  int metaAt = 0;
  Map<String, dynamic>? meta;
  List<String> pool = [];
  Map<String, int> trophies = {};

  @override
  void initState() { super.initState(); _init(); }

  Future<void> _init() async {
    _p = await SharedPreferences.getInstance();
    setState(() {
      tag = _p.getString('tag') ?? '';
      apiKey = _p.getString('key') ?? '';
      voice = _p.getBool('voice') ?? false;
      metaAt = _p.getInt('metaAt') ?? 0;
      playerName = _p.getString('name') ?? '';
      pool = _p.getStringList('pool') ?? [];
      trophies = Map<String, int>.from(jsonDecode(_p.getString('trophies') ?? '{}'));
      final m = _p.getString('meta'); // caché offline
      if (m != null) meta = jsonDecode(m) as Map<String, dynamic>;
      _tagCtl.text = tag; _keyCtl.text = apiKey;
    });
    _refreshMeta(silent: true);
    if (tag.isNotEmpty) _loadPlayer(silent: true);
  }

  void _toast(String t) { if (mounted) ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(t))); }

  /// Descarga meta.json (icono de nube). Si falla, se usa la copia guardada.
  Future<void> _refreshMeta({bool silent = false}) async {
    setState(() => busyMeta = true);
    try {
      final r = await http.get(Uri.parse('$kMetaUrl?t=${DateTime.now().millisecondsSinceEpoch}')).timeout(const Duration(seconds: 12));
      if (r.statusCode != 200) throw Exception('HTTP ${r.statusCode}');
      final body = utf8.decode(r.bodyBytes);
      final m = jsonDecode(body) as Map<String, dynamic>;
      final now = DateTime.now().millisecondsSinceEpoch;
      await _p.setString('meta', body); await _p.setInt('metaAt', now);
      if (mounted) setState(() { meta = m; metaAt = now; });
      if (!silent) _toast('Meta actualizado');
    } catch (_) {
      _toast(meta == null ? 'Sin meta: revisá la URL y la conexión' : 'Sin conexión: uso la copia guardada');
    } finally { if (mounted) setState(() => busyMeta = false); }
  }

  /// Perfil por la API oficial (vía proxy RoyaleAPI): arma el pool y los trofeos.
  Future<void> _loadPlayer({bool silent = false}) async {
    setState(() => busyPlayer = true);
    try {
      final t = tag.replaceAll('#', '').toUpperCase().replaceAll('O', '0');
      final r = await http.get(Uri.parse('$kProxy/players/%23$t'), headers: {'Authorization': 'Bearer $apiKey'}).timeout(const Duration(seconds: 12));
      if (r.statusCode == 404) throw 'Tag no encontrado';
      if (r.statusCode == 403) throw 'API key inválida o sin la IP del proxy permitida';
      if (r.statusCode != 200) throw 'Error ${r.statusCode}';
      final j = jsonDecode(utf8.decode(r.bodyBytes)) as Map<String, dynamic>;
      final bs = (j['brawlers'] as List).cast<Map<String, dynamic>>();
      final names = [for (final b in bs) b['name'].toString().toUpperCase()];
      final tr = {for (final b in bs) b['name'].toString().toUpperCase(): (b['trophies'] as num).toInt()};
      await _p.setString('name', j['name'].toString());
      await _p.setStringList('pool', names);
      await _p.setString('trophies', jsonEncode(tr));
      if (mounted) setState(() { playerName = j['name'].toString(); pool = names; trophies = tr; });
      if (!silent) _toast('Perfil actualizado');
    } catch (e) { _toast('Perfil: $e'); }
    finally { if (mounted) setState(() => busyPlayer = false); }
  }

  Future<void> _saveSetup() async {
    tag = _tagCtl.text.trim(); apiKey = _keyCtl.text.trim();
    await _p.setString('tag', tag); await _p.setString('key', apiKey);
    setState(() => editing = false);
    _loadPlayer();
  }

  /// Envía al servicio Android: {"pool", "meta", "trophies", "voice", "name"}
  Future<void> _startOverlay() async {
    if (meta == null) { _toast('Primero descargá el meta (icono de nube)'); return; }
    if (pool.isEmpty) _toast('Tu pool está vacío: el ban no podrá excluir tus brawlers');
    final payload = jsonEncode({'pool': pool, 'meta': meta, 'trophies': trophies, 'voice': voice, 'name': playerName});
    try {
      await _chan.invokeMethod('startOverlay', payload);
      _toast('Botón BD activo: tocalo sobre el draft');
    } on PlatformException catch (e) { _toast(e.message ?? 'Error al iniciar'); }
  }

  Widget _metaChip() {
    final h = metaAt == 0 ? 99999 : DateTime.now().difference(DateTime.fromMillisecondsSinceEpoch(metaAt)).inHours;
    final c = h < 24 ? Colors.green : h < 72 ? Colors.amber : Colors.red;
    final t = metaAt == 0 ? 'Meta sin descargar' : h < 24 ? 'Meta actualizado hoy' : h < 72 ? 'Meta de hace ${h ~/ 24} días' : 'Meta desactualizado';
    return Chip(label: Text(t, style: const TextStyle(color: Colors.black)), backgroundColor: c);
  }

  @override
  Widget build(BuildContext context) {
    final needSetup = tag.isEmpty || editing;
    return Scaffold(
      appBar: AppBar(
        title: const Text('BrawlDraft AI'),
        actions: [
          busyMeta
              ? const Padding(padding: EdgeInsets.all(14), child: SizedBox(width: 24, height: 24, child: CircularProgressIndicator(strokeWidth: 2)))
              : IconButton(tooltip: 'Recargar meta', icon: const Icon(Icons.cloud_download), onPressed: _refreshMeta),
          IconButton(tooltip: 'Tag y API key', icon: const Icon(Icons.settings), onPressed: () => setState(() => editing = true)),
        ],
      ),
      body: ListView(padding: const EdgeInsets.all(16), children: [
        if (needSetup) ...[
          const Text('Tu perfil', style: TextStyle(fontSize: 20, color: kGold)),
          const SizedBox(height: 8),
          TextField(controller: _tagCtl, decoration: const InputDecoration(labelText: 'Player Tag (#ABC123)', border: OutlineInputBorder())),
          const SizedBox(height: 8),
          TextField(controller: _keyCtl, decoration: const InputDecoration(labelText: 'API key de developer.brawlstars.com', border: OutlineInputBorder())),
          const SizedBox(height: 8),
          FilledButton(onPressed: _saveSetup, child: const Text('Guardar y cargar perfil')),
        ] else ...[
          Card(child: ListTile(
            title: Text(playerName.isEmpty ? tag : playerName, style: const TextStyle(fontSize: 20)),
            subtitle: Text('$tag • ${pool.length} brawlers'),
            trailing: busyPlayer ? const CircularProgressIndicator() : IconButton(icon: const Icon(Icons.refresh), onPressed: _loadPlayer),
          )),
          const SizedBox(height: 8),
          Align(alignment: Alignment.centerLeft, child: _metaChip()),
          SwitchListTile(title: const Text('Voz (TTS)'), value: voice, onChanged: (v) { setState(() => voice = v); _p.setBool('voice', v); }),
          TextButton.icon(
            onPressed: () async { await _tts.setLanguage('es-AR'); await _tts.speak('Equipo Azul, tu turno. Pica a Bo. Banea a Mortis.'); },
            icon: const Icon(Icons.volume_up), label: const Text('Probar voz')),
          const SizedBox(height: 8),
          SizedBox(height: 56, child: FilledButton(onPressed: _startOverlay, child: const Text('Activar botón flotante'))),
          const SizedBox(height: 8),
          OutlinedButton(onPressed: () => _chan.invokeMethod('stopOverlay'), child: const Text('Desactivar botón flotante')),
        ],
      ]),
    );
  }
}
