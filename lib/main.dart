import 'dart:async';
import 'dart:convert';
import 'package:flutter/services.dart';
import 'package:flutter/material.dart';
import 'package:flutter_tts/flutter_tts.dart';
import 'package:http/http.dart' as http;
import 'package:in_app_purchase/in_app_purchase.dart';
import 'package:shared_preferences/shared_preferences.dart';

// --- CONFIGURACIÓN ---
const kMetaUrl = 'https://mvila123.github.io/brawldraft-meta/meta.json'; 
const kApiBase = String.fromEnvironment('BS_API_BASE', defaultValue: 'https://bsproxy.royaleapi.dev/v1');
const kApiKey = String.fromEnvironment('BS_API_KEY');
const kProductId = 'leyenda_monthly';
const kRanks = ['Diamante I', 'Diamante II', 'Diamante III', 'Mítico I', 'Mítico II', 'Mítico III', 'Legendario', 'Maestro'];

class Bro {
  final String name; final int power, trophies;
  Bro(this.name, this.power, this.trophies);
  Map<String, dynamic> toJson() => {'n': name, 'p': power, 't': trophies};
  factory Bro.fromJson(Map j) => Bro(j['n'], j['p'], j['t']);
  factory Bro.fromApi(Map j) => Bro((j['name'] as String).toUpperCase(), j['power'] ?? 1, j['trophies'] ?? 0);
}

class St extends ChangeNotifier {
  final SharedPreferences p;
  Map? player; bool loading = false; String? error; 
  Map<String, dynamic>? metaData; 
  bool metaLoading = false;
  ProductDetails? product; StreamSubscription? _sub;
  final tts = FlutterTts();

  St(this.p) {
    final c = p.getString('cache');
    if (c != null) player = jsonDecode(c);
    final m = p.getString('metaCache');
    if (m != null) metaData = jsonDecode(m);
    _sub = InAppPurchase.instance.purchaseStream.listen(_onPurchase);
    InAppPurchase.instance.restorePurchases();
    loadProduct();
    loadMeta(); 
  }

  String? get tag => p.getString('tag');
  bool get legend => p.getBool('legend') ?? false;
  int get rank => p.getInt('rank') ?? 0;
  List<Bro> get bros => ((player?['bros'] as List?) ?? []).map((e) => Bro.fromJson(e)).toList();

  Future<void> loadMeta() async {
    metaLoading = true; notifyListeners();
    try {
      final r = await http.get(Uri.parse(kMetaUrl)).timeout(const Duration(seconds: 10));
      if (r.statusCode == 200) {
        metaData = jsonDecode(r.body);
        await p.setString('metaCache', r.body); 
      }
    } catch (e) {}
    metaLoading = false; notifyListeners();
  }

  Map<String, String> get _h => {'Authorization': 'Bearer $kApiKey'};
  String _enc(String t) => Uri.encodeComponent(t.startsWith('#') ? t : '#$t');

  Future<bool> connect(String t) async {
    loading = true; error = null; notifyListeners();
    try {
      final r = await http.get(Uri.parse('$kApiBase/players/${_enc(t.trim().toUpperCase())}'), headers: _h).timeout(const Duration(seconds: 10));
      if (r.statusCode != 200) throw 'Error ${r.statusCode}. Revisa tu Tag.';
      final j = jsonDecode(r.body);
      player = {
        'name': j['name'], 'trophies': j['trophies'], 
        'bros': (j['brawlers'] as List).map((b) => Bro.fromApi(b).toJson()).toList(),
      };
      await p.setString('tag', t.trim().toUpperCase());
      await p.setString('cache', jsonEncode(player));
      loading = false; notifyListeners(); return true;
    } catch (e) { error = '$e'; loading = false; notifyListeners(); return false; }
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
        return 'Activá "Mostrar sobre otras apps" y volvé a tocar.';
      }
      
      final cfg = jsonEncode({
        'pool': bros.where((b) => b.power >= 9).map((b) => b.name).toList(),
        'trophies': {for (final b in bros) b.name: b.trophies},
        'meta': metaData?['brawlers'] ?? {},
        'synergies': metaData?['synergies'] ?? {},
        'counters': metaData?['counters'] ?? {},
        'voice': legend, 
      });
      
      final ok = await ch.invokeMethod('start', {'cfg': cfg});
      return ok == true ? 'Listo. Abrí Brawl Stars y tocá BD.' : 'Cancelaste el permiso.';
    } catch (e) { return 'No disponible: $e'; }
  }
}

void main() async {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(App(St(await SharedPreferences.getInstance())));
}

class App extends StatelessWidget {
  final St st; const App(this.st, {super.key});
  @override
  Widget build(BuildContext c) => MaterialApp(
        title: 'BrawlDraft AI', debugShowCheckedModeBanner: false,
        theme: ThemeData.dark(useMaterial3: true).copyWith(
            colorScheme: ColorScheme.fromSeed(seedColor: Colors.purpleAccent, brightness: Brightness.dark)),
        home: ListenableBuilder(listenable: st, builder: (_, __) => st.tag == null ? Onboarding(st) : Home(st)),
      );
}

class Onboarding extends StatelessWidget {
  final St st; Onboarding(this.st, {super.key}); final ctl = TextEditingController();
  @override
  Widget build(BuildContext c) => Scaffold(body: SafeArea(child: Padding(padding: const EdgeInsets.all(24),
        child: Column(mainAxisAlignment: MainAxisAlignment.center, crossAxisAlignment: CrossAxisAlignment.stretch, children: [
          const Text('BrawlDraft AI V2.0', style: TextStyle(fontSize: 26, fontWeight: FontWeight.bold)),
          const SizedBox(height: 20),
          TextField(controller: ctl, textCapitalization: TextCapitalization.characters,
              decoration: const InputDecoration(border: OutlineInputBorder(), hintText: '#YOGPQRPJ9')),
          const SizedBox(height: 16),
          ListenableBuilder(listenable: st, builder: (_, __) => Column(children: [
            FilledButton(onPressed: st.loading ? null : () => st.connect(ctl.text), child: Text(st.loading ? 'Conectando...' : 'Conectar')),
            if (st.error != null) Padding(padding: const EdgeInsets.only(top: 8), child: Text(st.error!, style: const TextStyle(color: Colors.redAccent))),
          ])),
        ]))));
}

class Home extends StatelessWidget {
  final St st; const Home(this.st, {super.key});
  @override
  Widget build(BuildContext c) => ListenableBuilder(listenable: st, builder: (_, __) {
          return Scaffold(
            appBar: AppBar(
              title: Text(st.legend ? 'BrawlDraft · LEYENDA' : 'BrawlDraft · FREE'),
              actions: [
                IconButton(icon: Icon(st.metaLoading ? Icons.sync : Icons.cloud_done, color: st.metaData != null ? Colors.green : Colors.red), 
                  onPressed: () => st.loadMeta())
              ],
            ),
            body: ListView(padding: const EdgeInsets.all(16), children: [
              Text('${st.player?['name'] ?? ''}  ${st.tag}', style: const TextStyle(fontSize: 20, fontWeight: FontWeight.bold)),
              Text('Copas: ${st.player?['trophies']} · Rango: ${kRanks[st.rank]}'),
              const SizedBox(height: 20),
              FilledButton.icon(icon: const Icon(Icons.bubble_chart), label: const Text('Activar botón flotante'),
                  onPressed: () async { final m = await st.startFloating(); if (c.mounted) ScaffoldMessenger.of(c).showSnackBar(SnackBar(content: Text(m))); }),
              const SizedBox(height: 10),
              Text('Estado del Meta: ${st.metaData != null ? "Actualizado ✅" : "No descargado ❌"}', style: TextStyle(color: st.metaData != null ? Colors.green : Colors.red)),
            ]));
        });
}
