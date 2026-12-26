import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:http/http.dart' as http;
import 'package:shared_preferences/shared_preferences.dart';

const int MIN_POWER = 11;
const kMetaUrl = 'https://mvila123.github.io/brawldraft-meta/meta.json';
const kProxy = 'https://bsproxy.royaleapi.dev/v1';
const kBuiltInKey = String.fromEnvironment('BS_API_KEY');
const kGold = Color(0xFFF5C542);
const _chan = MethodChannel('bd/native');

const _acc = {
  'Á': 'A', 'À': 'A', 'Â': 'A', 'Ä': 'A', 'Ã': 'A',
  'É': 'E', 'È': 'E', 'Ê': 'E', 'Ë': 'E',
  'Í': 'I', 'Ì': 'I', 'Î': 'I', 'Ï': 'I',
  'Ó': 'O', 'Ò': 'O', 'Ô': 'O', 'Ö': 'O', 'Õ': 'O',
  'Ú': 'U', 'Ù': 'U', 'Û': 'U', 'Ü': 'U', 'Ñ': 'N', 'Ç': 'C',
};

String normKey(String s) {
  final up = s.toUpperCase().split('').map((c) => _acc[c] ?? c).join();
  return up
      .replaceAll('&', '_AND_')
      .replaceAll(RegExp(r'[^A-Z0-9]+'), '_')
      .replaceAll(RegExp(r'^_+|_+$'), '');
}

class AppError implements Exception {
  final String msg;
  AppError(this.msg);
}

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
  final _tagCtl = TextEditingController(), _keyCtl = TextEditingController();
  String tag = '', apiKey = '', playerName = '';
  bool voice = false, busyMeta = false, busyPlayer = false, editing = false;
  int metaAt = 0;
  String rank = 'DIAMANTE';
  Map<String, dynamic>? meta;
  List<Map<String, dynamic>> pool = [];

  @override
  void initState() {
    super.initState();
    _init();
  }

  Future<void> _init() async {
    _p = await SharedPreferences.getInstance();
    setState(() {
      tag = _p.getString('tag') ?? '';
      apiKey = _p.getString('key') ?? '';
      voice = _p.getBool('voice') ?? false;
      metaAt = _p.getInt('metaAt') ?? 0;
      rank = _p.getString('rank') ?? 'DIAMANTE';
      playerName = _p.getString('name') ?? '';
      try {
        pool = (jsonDecode(_p.getString('pool') ?? '[]') as List).cast<Map<String, dynamic>>();
        final m = _p.getString('meta');
        if (m != null) meta = jsonDecode(m) as Map<String, dynamic>;
      } catch (_) {}
      _tagCtl.text = tag;
      _keyCtl.text = apiKey;
    });
    _refreshMeta(silent: true);
    if (tag.isNotEmpty) _loadPlayer(silent: true);
  }

  void _toast(String t) {
    if (mounted) ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(t)));
  }

  Future<void> _refreshMeta({bool silent = false}) async {
    setState(() => busyMeta = true);
    try {
      final r = await http
          .get(Uri.parse('$kMetaUrl?t=${DateTime.now().millisecondsSinceEpoch}'))
          .timeout(const Duration(seconds: 12));
      if (r.statusCode != 200) throw AppError('Meta: HTTP ${r.statusCode}');
      final body = utf8.decode(r.bodyBytes);
      final m = jsonDecode(body) as Map<String, dynamic>;
      if (m['brawlers'] is! Map) throw AppError('Meta sin "brawlers"');
      final now = DateTime.now().millisecondsSinceEpoch;
      await _p.setString('meta', body);
      await _p.setInt('metaAt', now);
      if (mounted) setState(() { meta = m; metaAt = now; });
      if (!silent) _toast('Meta actualizado');
    } on TimeoutException {
      _toast(meta == null ? 'Sin meta: tiempo agotado' : 'Uso la copia guardada');
    } on SocketException {
      _toast(meta == null ? 'Sin meta y sin conexión' : 'Sin conexión: uso la copia guardada');
    } on AppError catch (e) {
      _toast(e.msg);
    } catch (_) {
      _toast(meta == null ? 'Sin meta: revisá la URL' : 'Meta ilegible: uso la copia guardada');
    } finally {
      if (mounted) setState(() => busyMeta = false);
    }
  }

  Future<void> _loadPlayer({bool silent = false}) async {
    setState(() => busyPlayer = true);
    try {
      final t = tag.replaceAll('#', '').trim().toUpperCase().replaceAll('O', '0');
      if (!RegExp(r'^[0289PYLQGRJCUV]{3,}$').hasMatch(t)) throw AppError('Tag inválido');
      final key = apiKey.isNotEmpty ? apiKey : kBuiltInKey;
      if (key.isEmpty) throw AppError('Falta la API key');
      final r = await http
          .get(Uri.parse('$kProxy/players/%23$t'), headers: {'Authorization': 'Bearer $key'})
          .timeout(const Duration(seconds: 12));
      if (r.statusCode == 404) throw AppError('Tag inválido: el jugador no existe');
      if (r.statusCode == 403) throw AppError('API key inválida o IP no permitida');
      if (r.statusCode != 200) throw AppError('Error ${r.statusCode}');
      final j = jsonDecode(utf8.decode(r.bodyBytes)) as Map<String, dynamic>;
      final items = <Map<String, dynamic>>[
        for (final b in (j['brawlers'] as List).cast<Map<String, dynamic>>())
          {
            'n': normKey(b['name'].toString()),
            'p': ((b['power'] as num?) ?? 0).toInt(),
            't': ((b['trophies'] as num?) ?? 0).toInt(),
          },
      ]..sort((a, b) => (b['t'] as int).compareTo(a['t'] as int));
      await _p.setString('name', j['name'].toString());
      await _p.setString('pool', jsonEncode(items));
      if (mounted) setState(() { playerName = j['name'].toString(); pool = items; });
      if (!silent) {
        _toast(_eligible == 0
            ? 'Perfil cargado, pero ningún brawler tiene poder $MIN_POWER+'
            : 'Perfil actualizado ($_eligible P11+)');
      }
    } on TimeoutException {
      _toast('Perfil: tiempo agotado');
    } on SocketException {
      _toast('Perfil: sin conexión');
    } on AppError catch (e) {
      _toast(e.msg);
    } catch (_) {
      _toast('Perfil: error inesperado');
    } finally {
      if (mounted) setState(() => busyPlayer = false);
    }
  }

  Future<void> _saveSetup() async {
    tag = _tagCtl.text.trim();
    apiKey = _keyCtl.text.trim();
    await _p.setString('tag', tag);
    await _p.setString('key', apiKey);
    await _p.setString('rank', rank);
    setState(() => editing = false);
    _loadPlayer();
  }

  Future<void> _startOverlay() async {
    if (meta == null) { _toast('Sin meta: tocá la nube'); return; }
    if (_eligible == 0) { _toast('Sin pool: ningún brawler con poder $MIN_POWER+'); return; }
    final payload = jsonEncode({
      'name': playerName,
      'tag': tag,
      'pool': pool,
      'meta': meta,
      'voice': voice,
      'draft_rank': rank,
    });
    try {
      await _chan.invokeMethod('startOverlay', payload);
      _toast('Botón BD activo: tocalo sobre el draft');
    } on PlatformException catch (e) {
      _toast(e.message ?? 'Error al iniciar');
    }
  }

  Future<void> _stopOverlay() async {
    try {
      await _chan.invokeMethod('stopOverlay');
      _toast('Botón flotante desactivado');
    } on PlatformException catch (e) {
      _toast(e.message ?? 'Error al detener');
    }
  }

  int get _eligible => pool.where((e) => (e['p'] as int) >= MIN_POWER).length;

  static const _ranks = {
    'DIAMANTE': 'Diamante',
    'MITICO': 'Mítico',
    'LEGENDARIO': 'Legendario',
    'MAESTRO': 'Maestro',
  };

  Widget _rankField() => DropdownButtonFormField<String>(
        value: rank,
        decoration: const InputDecoration(
          labelText: 'Rango del draft',
          border: OutlineInputBorder(),
        ),
        items: [for (final e in _ranks.entries) DropdownMenuItem(value: e.key, child: Text(e.value))],
        onChanged: (v) {
          if (v == null) return;
          setState(() => rank = v);
          _p.setString('rank', v);
        },
      );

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
          TextField(
            controller: _keyCtl,
            decoration: InputDecoration(
              labelText: 'API key de developer.brawlstars.com',
              helperText: kBuiltInKey.isNotEmpty ? 'Opcional: este build ya trae una' : null,
              border: const OutlineInputBorder(),
            ),
          ),
          const SizedBox(height: 8),
          _rankField(),
          const SizedBox(height: 8),
          FilledButton(onPressed: _saveSetup, child: const Text('Guardar y cargar perfil')),
        ] else ...[
          Card(
            child: ListTile(
              title: Text(playerName.isEmpty ? tag : playerName, style: const TextStyle(fontSize: 20)),
              subtitle: Text('$tag • $_eligible brawlers con poder $MIN_POWER+ (de ${pool.length})'),
              trailing: busyPlayer
                  ? const CircularProgressIndicator()
                  : IconButton(icon: const Icon(Icons.refresh), onPressed: _loadPlayer),
            ),
          ),
          const SizedBox(height: 8),
          Align(alignment: Alignment.centerLeft, child: _metaChip()),
          const SizedBox(height: 8),
          _rankField(),
          SwitchListTile(
            title: const Text('Voz'),
            subtitle: const Text('Se guarda; el audio llega en una versión futura'),
            value: voice,
            onChanged: (v) { setState(() => voice = v); _p.setBool('voice', v); },
          ),
          const SizedBox(height: 8),
          SizedBox(height: 56, child: FilledButton(onPressed: _startOverlay, child: const Text('Activar botón flotante'))),
          const SizedBox(height: 8),
          OutlinedButton(onPressed: _stopOverlay, child: const Text('Desactivar botón flotante')),
        ],
      ]),
    );
  }
}