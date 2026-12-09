// BrawlDraft AI - Asistente no oficial para Brawl Stars.
import 'dart:async';
import 'dart:convert';
import 'dart:ui' as ui;
import 'package:flutter/services.dart';
import 'package:flutter/material.dart';
import 'package:flutter_tts/flutter_tts.dart';
import 'package:google_mobile_ads/google_mobile_ads.dart';
import 'package:http/http.dart' as http;
import 'package:in_app_purchase/in_app_purchase.dart';
import 'package:intl/intl.dart';
import 'package:shared_preferences/shared_preferences.dart';

// ---------- CONFIG ----------
const kApiBase = String.fromEnvironment('BS_API_BASE', defaultValue: 'https://api.brawlstars.com/v1');
const kApiKey = String.fromEnvironment('BS_API_KEY');
const kProductId = 'leyenda_monthly';
const kInterstitialId = 'ca-app-pub-3940256099942544/1033173712'; 
const kEnableExitAd = false; 
final kSeasonStart = DateTime(2026, 11, 1); 
const kRanks = ['Diamante I', 'Diamante II', 'Diamante III', 'Mítico I', 'Mítico II', 'Mítico III', 'Legendario', 'Maestro'];

const kMeta = <String, List<String>>{
  'Gem Grab': ['EMZ', 'PAM', 'POCO', 'BYRON', 'SQUEAK', 'GRIFF', 'MANDY', 'BIBI'],
  'Brawl Ball': ['BIBI', 'FRANK', 'EL PRIMO', 'MAX', 'MORTIS', 'RICO', 'STU', 'ROSA'],
  'Heist': ['COLETTE', 'DYNAMIKE', 'HANK', 'RICO', 'PIPER', 'BROCK', 'STU', 'BARLEY'],
  'Bounty': ['PIPER', 'BEA', 'BROCK', 'RICO', 'BELLE', 'ANGELO', 'STU', 'EMZ'],
  'Hot Zone': ['EMZ', 'BARLEY', 'POCO', 'SPIKE', 'GRIFF', 'BIBI', 'ROSA', 'STU'],
  'Knockout': ['PIPER', 'BEA', 'BROCK', 'BELLE', 'RICO', 'STU', 'ANGELO', 'MANDY'],
};
const kSolo = ['BIBI', 'RICO', 'STU', 'EMZ'];
const kRoles = <String, String>{
  'FRANK': 'tank', 'EL PRIMO': 'tank', 'BULL': 'tank', 'ROSA': 'tank', 'DARRYL': 'tank',
  'BARLEY': 'lanzador', 'DYNAMIKE': 'lanzador', 'GRIFF': 'lanzador',
  'POCO': 'apoyo', 'PAM': 'apoyo', 'BYRON': 'apoyo',
  'MORTIS': 'asesino', 'STU': 'asesino', 'EDGAR': 'asesino',
  'PIPER': 'tirador', 'BEA': 'tirador', 'RICO': 'tirador', 'BROCK': 'tirador',
};

class Bro {
  final String name; final int power, trophies; final bool gadget, star;
  Bro(this.name, this.power, this.trophies, this.gadget, this.star);
  Map<String, dynamic> toJson() => {'n': name, 'p': power, 't': trophies, 'g': gadget, 's': star};
  factory Bro.fromJson(Map j) => Bro(j['n'], j['p'], j['t'], j['g'], j['s']);
  factory Bro.fromApi(Map j) => Bro((j['name'] as String).toUpperCase(), j['power'] ?? 1,
      j['trophies'] ?? 0, (j['gadgets'] as List? ?? []).isNotEmpty, (j['starPowers'] as List? ?? []).isNotEmpty);
}

class St extends ChangeNotifier {
  final SharedPreferences p;
  Map? player; bool loading = false; String? error; bool tilt = false;
  bool brawlOpen = false; bool cancelEntryAd = false; ProductDetails? product; StreamSubscription? _sub;
  final tts = FlutterTts();

  St(this.p) {
    final c = p.getString('cache');
    if (c != null) player = jsonDecode(c);
    _sub = InAppPurchase.instance.purchaseStream.listen(_onPurchase);
    InAppPurchase.instance.restorePurchases();
    loadProduct();
  }

  String? get tag => p.getString('tag');
  bool get legend => p.getBool('legend') ?? false;
  int get rank => p.getInt('rank') ?? 0;
  int get peak => p.getInt('peak') ?? 0;
  bool get voice => legend && (p.getBool('voice') ?? true);
  bool get droppedByReset => peak > rank && rank <= 2;
  bool get week1 => DateTime.now().difference(kSeasonStart).inDays < 7;
  bool get violetMode => rank >= 3;
  List<Bro> get bros => ((player?['bros'] as List?) ?? []).map((e) => Bro.fromJson(e)).toList();

  Future<void> setRank(int r, int pk) async { await p.setInt('rank', r); await p.setInt('peak', pk); notifyListeners(); }
  Future<void> setVoice(bool v) async { await p.setBool('voice', v); notifyListeners(); }
  Future<void> logout() async { await p.remove('tag'); await p.remove('cache'); player = null; notifyListeners(); }

  Map<String, String> get _h => {'Authorization': 'Bearer $kApiKey'};
  String _enc(String t) => Uri.encodeComponent(t.startsWith('#') ? t : '#$t');

  Future<bool> connect(String t) async {
    loading = true; error = null; notifyListeners();
    try {
      final r = await http.get(Uri.parse('$kApiBase/players/${_enc(t.trim().toUpperCase())}'), headers: _h)
          .timeout(const Duration(seconds: 10));
      if (r.statusCode != 200) throw 'Tag inválido o API caída (${r.statusCode})';
      final j = jsonDecode(r.body);
      player = {
        'name': j['name'], 'trophies': j['trophies'], 'best': j['highestTrophies'],
        'bros': (j['brawlers'] as List).map((b) => Bro.fromApi(b).toJson()).toList(),
      };
      await p.setString('tag', t.trim().toUpperCase());
      await p.setString('cache', jsonEncode(player));
      loading = false; notifyListeners(); return true;
    } catch (e) { error = '$e'; loading = false; notifyListeners(); return false; }
  }

  // 1 draft gratis cada 12 horas
  bool useDraft() {
    if (legend) return true; 
    final now = DateTime.now().millisecondsSinceEpoch;
    final lastUsed = p.getInt('lastDraftTime') ?? 0;
    const twelveHoursMs = 12 * 60 * 60 * 1000;
    if (now - lastUsed >= twelveHoursMs) {
      p.setInt('lastDraftTime', now);
      return true;
    }
    return false;
  }

  bool canShowAd() {
    if (legend || brawlOpen) return false;
    final last = p.getInt('lastAd') ?? 0;
    return DateTime.now().millisecondsSinceEpoch - last > 2 * 3600 * 1000;
  }
  
  void showInterstitial({VoidCallback? onDone}) {
    InterstitialAd.load(adUnitId: kInterstitialId, request: const AdRequest(),
      adLoadCallback: InterstitialAdLoadCallback(
        onAdLoaded: (ad) {
          if (cancelEntryAd || !canShowAd()) { ad.dispose(); onDone?.call(); return; }
          p.setInt('lastAd', DateTime.now().millisecondsSinceEpoch);
          ad.fullScreenContentCallback = FullScreenContentCallback(
              onAdDismissedFullScreenContent: (a) { a.dispose(); onDone?.call(); });
          ad.show();
        },
        onAdFailedToLoad: (_) => onDone?.call()));
  }

  Future<void> loadProduct() async {
    try {
      final r = await InAppPurchase.instance.queryProductDetails({kProductId});
      if (r.productDetails.isNotEmpty) { product = r.productDetails.first; notifyListeners(); }
    } catch (_) {}
  }
  
  void _onPurchase(List<PurchaseDetails> list) async {
    for (final d in list) {
      if (d.productID == kProductId && (d.status == PurchaseStatus.purchased || d.status == PurchaseStatus.restored)) {
        await p.setBool('legend', true); notifyListeners();
      }
      if (d.pendingCompletePurchase) await InAppPurchase.instance.completePurchase(d);
    }
  }
  void buy() { if (product != null) InAppPurchase.instance.buyNonConsumable(purchaseParam: PurchaseParam(productDetails: product!)); }

  static const ch = MethodChannel('bd/native');
  Future<String> startFloating() async {
    try {
      if (await ch.invokeMethod('hasOverlay') != true) {
        await ch.invokeMethod('askOverlay');
        return 'Activá "Mostrar sobre otras apps" para BrawlDraft y volvé a tocar el botón.';
      }
      final cfg = jsonEncode({
        'pool': pool(), 'trophies': {for (final b in bros) b.name: b.trophies}, 'meta': kMeta, 'solo': kSolo,
        'all': {...kMeta.values.expand((e) => e), ...kSolo, ...bros.map((b) => b.name)}.toList(),
        'week1': week1, 'violet': violetMode, 'voice': voice,
        'mode': p.getString('lastMode') ?? kMeta.keys.first, 'debug': true,
      });
      final ok = await ch.invokeMethod('start', {'cfg': cfg});
      return ok == true ? 'Listo. Abrí Brawl Stars y tocá BD en el draft.' : 'Cancelaste el permiso de captura.';
    } catch (e) { return 'No disponible: $e'; }
  }

  List<String> pool() {
    var l = bros.where((b) => b.power >= 11).toList();
    if (l.length < 8) l = bros.where((b) => b.power >= 9).toList();
    l.sort((a, b) => b.trophies.compareTo(a.trophies));
    return l.take(8).map((b) => b.name).toList();
  }
  
  bool mateWeak(String? mate, String mode) => mate != null && !(kMeta[mode]!.contains(mate));
  List<String> top3(String mode, String? mate) {
    final meta = kMeta[mode]!; final tb = {for (final b in bros) b.name: b.trophies};
    final solo = mateWeak(mate, mode) || week1;
    var c = pool();
    if (mate != null && kRoles[mate] != null) c = c.where((n) => kRoles[n] != kRoles[mate]).toList();
    double score(String n) {
      final i = meta.indexOf(n);
      return (i < 0 ? 0 : (10 - i)) + (tb[n] ?? 0) / 100 + (solo && kSolo.contains(n) ? 8 : 0) + (violetMode && i >= 0 ? 3 : 0);
    }
    c.sort((a, b) => score(b).compareTo(score(a)));
    return c.take(3).toList();
  }
  
  String ban(String mode, List<String> picks) => kMeta[mode]!.firstWhere((n) => !picks.contains(n), orElse: () => kMeta[mode]!.first);
  Future<void> speak(String t) async { await tts.setLanguage('es-AR'); await tts.speak(t); }
}

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  await MobileAds.instance.initialize();
  runApp(App(St(await SharedPreferences.getInstance())));
}

class App extends StatelessWidget {
  final St st; const App(this.st, {super.key});
  @override
  Widget build(BuildContext c) => MaterialApp(
        title: 'BrawlDraft AI', debugShowCheckedModeBanner: false,
        theme: ThemeData.dark(useMaterial3: true).copyWith(
            colorScheme: ColorScheme.fromSeed(seed: Colors.purpleAccent, brightness: Brightness.dark)),
        home: ListenableBuilder(listenable: st, builder: (_, __) => st.tag == null ? Onboarding(st) : Home(st)),
      );
}

class Onboarding extends StatelessWidget {
  final St st; Onboarding(this.st, {super.key}); final ctl = TextEditingController();
  @override
  Widget build(BuildContext c) => Scaffold(body: SafeArea(child: Padding(padding: const EdgeInsets.all(24),
        child: Column(mainAxisAlignment: MainAxisAlignment.center, crossAxisAlignment: CrossAxisAlignment.stretch, children: [
          const Text('Tus brawlers, tu nivel, tus picks', style: TextStyle(fontSize: 26, fontWeight: FontWeight.bold)),
          const SizedBox(height: 20),
          TextField(controller: ctl, textCapitalization: TextCapitalization.characters,
              decoration: const InputDecoration(border: OutlineInputBorder(), hintText: '#2PP...')),
          const SizedBox(height: 8),
          const Text('Solo tu Tag público, sin contraseña.', style: TextStyle(color: Colors.white60)),
          const SizedBox(height: 16),
          ListenableBuilder(listenable: st, builder: (_, __) => Column(children: [
            FilledButton(onPressed: st.loading ? null : () => st.connect(ctl.text), child: Text(st.loading ? 'Conectando...' : 'Conectar')),
            if (st.error != null) Padding(padding: const EdgeInsets.only(top: 8), child: Text(st.error!, style: const TextStyle(color: Colors.redAccent))),
          ])),
        ]))));
}

class Home extends StatefulWidget {
  final St st; const Home(this.st, {super.key});
  @override State<Home> createState() => _HomeState();
}

class _HomeState extends State<Home> {
  St get st => widget.st; bool adNote = false;
  @override
  void initState() {
    super.initState();
    st.cancelEntryAd = false;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (st.canShowAd()) st.showInterstitial(onDone: () { if (mounted && !st.legend) setState(() => adNote = true); });
    });
  }

  @override
  Widget build(BuildContext c) => ListenableBuilder(listenable: st, builder: (_, __) {
          final b = [...st.bros]..sort((a, b) => b.trophies.compareTo(a.trophies));
          return Scaffold(
            appBar: AppBar(title: Text(st.legend ? 'BrawlDraft · LEYENDA' : 'BrawlDraft · Diamante'),
                actions: [IconButton(icon: const Icon(Icons.settings), onPressed: () => Navigator.push(c, MaterialPageRoute(builder: (_) => Settings(st))))]),
            body: ListView(padding: const EdgeInsets.all(16), children: [
              if (adNote) Card(child: ListTile(
                  title: const Text('Mientras jugás, nunca vas a ver otro anuncio. ¿Querés sacarlo para siempre?'),
                  trailing: TextButton(onPressed: () => Navigator.push(c, MaterialPageRoute(builder: (_) => Legend(st))), child: const Text('LEYENDA')))),
              Text('${st.player?['name'] ?? ''}  ${st.tag}', style: const TextStyle(fontSize: 20, fontWeight: FontWeight.bold)),
              Text('Copas: ${st.player?['trophies']} · Rango: ${kRanks[st.rank]}'),
              const SizedBox(height: 12),
              FilledButton.icon(icon: const Icon(Icons.sports_esports), label: const Text('Empezar Draft'),
                  onPressed: () { st.cancelEntryAd = true; Navigator.push(c, MaterialPageRoute(builder: (_) => Draft(st))); }),
              const SizedBox(height: 8),
              FilledButton.tonalIcon(icon: const Icon(Icons.bubble_chart), label: const Text('Activar botón flotante'),
                  onPressed: () async { final m = await st.startFloating(); if (mounted) ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(m))); }),
            ]));
        });
}

class Draft extends StatefulWidget {
  final St st; const Draft(this.st, {super.key});
  @override State<Draft> createState() => _DraftState();
}

class _DraftState extends State<Draft> {
  St get st => widget.st; String mode = kMeta.keys.first; String? mate; List<String>? picks; String? ban; bool blocked = false;
  void calc() {
    st.p.setString('lastMode', mode);
    if (!st.useDraft()) { setState(() => blocked = true); return; }
    final p = st.top3(mode, mate); final b = st.ban(mode, p);
    setState(() { picks = p; ban = b; blocked = false; });
    if (st.voice && p.isNotEmpty) st.speak('Picá ${p.first}, baneá $b');
  }
  @override
  Widget build(BuildContext c) {
    final names = ({...kMeta.values.expand((e) => e)}.toList()..sort());
    return Scaffold(appBar: AppBar(title: const Text('Draft')), body: ListView(padding: const EdgeInsets.all(16), children: [
      DropdownButtonFormField<String>(value: mode, decoration: const InputDecoration(labelText: 'Modo'),
          items: kMeta.keys.map((m) => DropdownMenuItem(value: m, child: Text(m))).toList(), onChanged: (v) => setState(() => mode = v!)),
      DropdownButtonFormField<String?>(value: mate, decoration: const InputDecoration(labelText: 'Pick de tu compañero (opcional)'),
          items: [const DropdownMenuItem(value: null, child: Text('Todavía no pickeó')), ...names.map((n) => DropdownMenuItem(value: n, child: Text(n)))],
          onChanged: (v) => setState(() => mate = v)),
      const SizedBox(height: 12),
      FilledButton(onPressed: calc, child: const Text('Calcular picks')),
      if (blocked) Card(color: const Color(0xFF3B1F5E), child: Padding(padding: const EdgeInsets.all(12), child: Column(children: [
        const Text('Usaste tu draft gratis. Esperá 12 horas o hacete LEYENDA.'),
        TextButton(onPressed: () => Navigator.push(c, MaterialPageRoute(builder: (_) => Legend(st))), child: const Text('Hacerme LEYENDA')),
      ]))),
      if (picks != null) ...[
        const SizedBox(height: 12),
        for (var i = 0; i < picks!.length; i++) ListTile(leading: CircleAvatar(child: Text('${i + 1}')), title: Text(picks![i])),
        ListTile(leading: const Icon(Icons.block, color: Colors.redAccent), title: Text('Ban: $ban')),
      ],
    ]));
  }
}

class Legend extends StatelessWidget {
  final St st; const Legend(this.st, {super.key});
  @override
  Widget build(BuildContext c) => Scaffold(appBar: AppBar(title: const Text('LEYENDA')), body: ListenableBuilder(listenable: st, builder: (_, __) {
        final pd = st.product; 
        return Padding(padding: const EdgeInsets.all(24), child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
          const Text('Sin anuncios, drafts ilimitados, voz y Anti-Tilt.', style: TextStyle(fontSize: 18)),
          const SizedBox(height: 24),
          if (st.legend) const Text('Ya sos LEYENDA. 💜', textAlign: TextAlign.center)
          else if (pd == null) const Text('Precio no disponible. Probá desde Google Play.', textAlign: TextAlign.center)
          else ...[
            Text(pd.price, textAlign: TextAlign.center, style: const TextStyle(fontSize: 28, fontWeight: FontWeight.bold)),
            const SizedBox(height: 12),
            FilledButton(onPressed: st.buy, child: Text('Hacerme LEYENDA - ${pd.price} / mes')),
          ],
        ]));
      }));
}

class Settings extends StatefulWidget {
  final St st; const Settings(this.st, {super.key});
  @override State<Settings> createState() => _SettingsState();
}

class _SettingsState extends State<Settings> {
  St get st => widget.st; late int rank = st.rank, peak = st.peak; final ctl = TextEditingController();
  @override
  Widget build(BuildContext c) => Scaffold(appBar: AppBar(title: const Text('Ajustes')), body: ListView(padding: const EdgeInsets.all(16), children: [
        TextField(controller: ctl, decoration: InputDecoration(labelText: 'Cambiar Tag (actual: ${st.tag})')),
        FilledButton(onPressed: () async { if (await st.connect(ctl.text) && mounted) Navigator.pop(context); }, child: const Text('Conectar otro Tag')),
        const Divider(),
        DropdownButtonFormField<int>(value: rank, decoration: const InputDecoration(labelText: 'Rango actual'),
            items: [for (var i = 0; i < kRanks.length; i++) DropdownMenuItem(value: i, child: Text(kRanks[i]))], onChanged: (v) => setState(() => rank = v!)),
        FilledButton(onPressed: () => st.setRank(rank, peak), child: const Text('Guardar rango')),
        if (st.legend) SwitchListTile(title: const Text('Voz'), value: st.voice, onChanged: st.setVoice),
        TextButton(onPressed: () { st.logout(); Navigator.popUntil(context, (r) => r.isFirst); }, child: const Text('Desconectar Tag')),
      ]));
}
