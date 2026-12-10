# WhyNotAC — Yol haritası

**Tarih:** 2026-10-15. **Kaynaklar:** iki denetim. Birincisi denetim ve araştırma çalışmasıdır
(2026-10-07, 231 madde). İkincisi doğrulama ve ürün boşluk analizidir (2026-10-09, 60 madde). Madde
kimlikleri (`PHY-M3`, `VAL-10` gibi) bu çalışmalardan gelir. Bu dosya sırayı ve kapıları belirler.
Normatif kurallar [POLICY.md](POLICY.md)'dedir; ikisi çelişirse POLICY geçerlidir.

## Bugünkü durum

| Katman | Durum | Ayrıntı |
|---|---|---|
| Ağ kenarı: bayt düzeyinde dinleme, uzlaştırma, transaction sandviçi | Tamam | [Faz 2b-1](phases/PHASE-2B-1-REPORT.md) |
| Client kimliği, topoloji, beyanlar (güven düzeyleriyle) | Tamam | `AUTHENTICATED_*`, `CLAIMED_BY_PROXY`, `UNAUTHENTICATED`, offline `AUTH_PLUGIN_CONFIRMED` (`AuthPluginHook`) ve imzalı Velocity kenar kanalı (`whynotac-velocity`, `NET-01`) |
| Client'ın dünyası, varlıkları, envanteri, kendi oyuncusu (client sırasıyla) | Tamam | [2b-3](phases/PHASE-2B-3-REPORT.md), [2b-5](phases/PHASE-2B-5-REPORT.md), [2b-6](phases/PHASE-2B-6-REPORT.md), [2b-7](phases/PHASE-2B-7-REPORT.md), [2b-8](phases/PHASE-2B-8-REPORT.md) |
| Kanıt, politika, vaka, dosya, bağımsız `verify` | Tamam | [Slice 0](phases/SLICE-0-REPORT.md) |
| Kontroller: `tick-framing` (P-M), `client-clock` (P-M), `attack-reach` (P-A), `attack-aim` (P-M), `use-aim` (P-M), `break-time` (P-M), `prediction-sequence` (P-M), `action-grammar` (P-M), `packet-bounds` (P-M, v2), `movement` (P-M), `click-pattern` (S), `aim-pattern` (S, v2), `container-timing` (S), `scaffold-pattern` (S), `transaction-order` (P-M) | SHADOW (+ `mitigate-pilot` şablonu) | Dürüst trafikte 0 vaka: E2E, gerçek client, yük; canlı hile + etkisizleştirme E2E (`tools/e2e/run_cheat_e2e.sh`) CI'da doğrulanır |
| Kayıt, takma ad, veri sahibi talepleri | Tamam | [docs/privacy](privacy/README.md) |
| Gerçek client, E2E, hile/mitigation E2E, interop, yük testi | CI'da / araçta | `tools/realclient`, `tools/e2e` (`run_e2e.sh`, `run_proxy_e2e.sh`, `run_cheat_e2e.sh`), `tools/load` |
| Hareket fiziği (`whynotac-physics`) | Yaya, süzülme ve binekler tamam | Çarpışma çekirdeği resmi client'ın koduyla; yaya hareket adımı (otomatik zıplama, hız değiştiricileri, efektler, eşya kullanımı, tırmanma, slime/yatak sekmesi, çit/duvar üstü, su (akıntı, yüzme, göz), sürünme, içinden etki eden bloklar (ağ, çalı, bal, kabarcık sütunu, toz kar), lav (Nether'in hızlı lavı dahil), iskele, dünya sınırı, suda riptide ve dönme saldırısı), elytra ile süzülme ve roket, tekne, at, domuz, strider, happy ghast, nautilus ve deve gerçek client'ın parkuruyla bit bit aynı; sunucu tarafı `movement` kontrolü (sürülen binekler dahil) SHADOW'da, canlıların itmesini takımlarıyla (görev #33), client'ın henüz işlemediği ama adım için eşdeğer blok değişikliklerini (görev #50), sunucunun hızını (savrulma, patlama, mızrak hamlesi) ve koyduğu dönüşü (yanıtıyla, görev #93) izliyor; gerçek client oturumunda 0 açıklanamayan tick |
| Karar ve kalıcı depolama (`whynotac-verdict`, `whynotac-storage`) | Temel çekirdek tamam | `DependencyGroup`, `VerdictConfig` (`CFG-01`), `CircuitBreaker` / kill-switch (`VER-12`), `FalseBanBudget` (`VER-08`), SHA-256 `EvidenceCertificate` (`VER-07`), asenkron `SecondVerifier` (`VER-05`/`VER-06`), `AuditLedger` (hash zinciri + HMAC + `PROD-13`), `SubjectProfileStore` (`STO-03`), `ReviewWorkflow` (`ADM-02`/`VER-15`) ve Paper yumuşak hafifletme devrede; varsayılan profil `SHADOW` |
| Yapay zekâ ve önceliklendirme (`whynotac-ai`) | Çekirdek tamam (cezasız) | `BehavioralFeatureExtractor` (`AI-01`), `AccountBaselineModel` (`AI-02`), Ville güvenlikli `EValueProcess` + `ProbeScheduler` (`AI-04`/`AI-05`), `AiAdvisor` vaka puanlama ve `/whynotac ai` |

## Kapı kuralı

Her adım bir kapıyla biter. Kapı, aşağıdakilerin hepsinin CI'da yeşil olmasıdır:
- birim ve uyum testleri;
- E2E (yalın ve interop);
- gerçek client;
- dürüst trafikte 0 vaka (E2E, gerçek client, yük testi).

Yeni bir kontrol SHADOW başlar. ARMED'a yalnızca POLICY'deki koşullarla geçer.

## Faz 3 — Hareket fiziği (çekirdek)

Hareketle ilgili her P-A kanıtı bu motora dayanır. Motor, client'ın tick'ini bit bit yeniden üretir.
Bilinmeyen her şeyi sınırlı bir küme olarak taşır; tek bir toplu tolerans kullanmaz.

1. **Tick'in yeniden kurulması** (`PHY-A1`, `PHY-M17`, `PHY-M18`): paketlerin hangi client
   tick'inde uygulandığı, gönderim kuralları (2·10⁻⁴ eşiği, 20 tikte bir hatırlatma), yüklenme ve
   tick hızı. Var olan tick-framing ve öz-oyuncu replikasının üzerine kurulur.
2. **Çarpışma çekirdeği** (`PHY-A4`, `F8`): client'ın kendi çarpışma kodu bit bit uygulanır
   (Paper'ın Moonrise çarpışması değil). Şekiller oyunun kendisinden alınır. Basamak çıkma ve
   destek bloğu dahildir. Uyum testleri `whynotac-conformance`'tadır.
3. **Girdi ve yürüme** (`PHY-M1`–`PHY-M4`, `PHY-A8`, `PHY-M15`): tuşlar ve hareket vektörü,
   koşma durum makinesi, sürtünme, yerçekimi özniteliği, etkiler, öznitelik değiştirici sırası.
4. **Küme motoru** (`PHY-A5`, `PHY-A7`): kesin hızlı yol, aralık aritmetiğiyle kapsama, sınırda
   dallanma. Platforma bağlı kayan nokta noktaları kayıt altındadır.
5. **Ortam** (`PHY-M5`–`PHY-M9`, `PHY-M19`, `PHY-M20`, görev #33): duruş ve boyut, tırmanma,
   blok içi etkiler, sekme, akışkanlar, iten bloklar ve varlıklar, dünya sınırı.
6. **İtmeler** (`PHY-M10`–`PHY-M14`, `PHY-M21`, `PHY-M22`): sunucu hızı ve patlamalar, elytra ve
   roket, riptide, mızrak, binekler, sunucunun client'ı ezen durumları.
7. **Bu motorun üzerindeki kontroller:** hareket kümesi dışı konum (P-A), savrulmanın uygulanması
   (`C6`), zemin bayrağı, birikimli tick sayısı (`M5`, `VER-19`).

**Faz 3 kapısı:** gerçek client'ın tick başına doğruluk kaydı (`PHY-A9`) var. Bir senaryo
matrisinde, client'ın her tikteki durumu motorun kümesinin içinde olmalıdır. Sunucu içi oyuncu
fiziğiyle diferansiyel fuzz testi de yapılmalıdır (`PHY-A10`). Yapıldı, iki katmanda; ikisi de resmi oyunun kendi koduna
karşı ve her koşuda yeni tohumla. Çarpışma çekirdeği client'ın `VoxelShape`/`Shapes`/`Entity` koduyla rastgele 50.000
durumda bit bit karşılaştırılır. Tüm hareket adımı için kahin gerçek client'ın kendi fiziğidir: parkur üzerinde
üç rastgele yürüyüş (`fuzz.py`: başlangıç, bakış yönü, hareket, zıplama, eğilme ve koşma tuşları tohumdan) yapılır, her
tiki motorla ve takipçiyle karşılaştırılır. İlk koşuda yürüyüşlerin 632 tikinin hepsi iddia edildi ve açıklandı; hareket
paketi gönderen 491 tikin her birinde client'ın kendi durumu hipotezlerdendi (`walkTruthFound` kapısı). Sunucunun kendi
oyuncu kodu client'ın hareket adımını koşmaz (yalnızca `move` ile çarpışma); bu yüzden kahin client'tır.

## Faz 3b — Savaş ve dünya etkileşimi (fizikle paralel)

- Varlık kutuları (görev #37): kutup ayısının client'ta oynayan ayağa kalkma animasyonu izlenir. Bir tik içinde
  birkaç kez değişen ölçekte kutu en büyüğüyle sınırlanır. Gerekçesiyle iddia edilmeyenler: shulker ve wind charge
  (client kendisi taşır), asılı varlıklar, ender ejderhasının parçaları (client yerleştirir). Mermilerin
  seçilebilirliği bilinmez sayılır, iddiayı engellemez.
- Tick dilbilgisi (`G1`, `G2`): saldırının ardından el sallama ve client'ın eylemlerinin (saldırı, eşya kullanma,
  blok kırma, hotbar) tikin hareketinden önce gelmesi `action-grammar` ile yapıldı (görev #56). Eylem bağlamından
  (`G3`) sunucunun açtığı menü ekrandayken eylem ya da yürüme tuşu (`action-grammar`) ve eşya kullanırken saldırı,
  etkileşim ya da yeni kullanım (`movement`) yapıldı (görev #57).
- Bakış ve engel (`C2`): saldırılan varlığın tikin bakışıyla kesişmesi (görev #58) ve bakışın ona, kesin durduran
  bir bloktan önce değmesi (duvar arkasından vuruş, görev #59) `attack-aim` ile yapıldı; blokların seçim (outline)
  şekilleri resmi client'tan.
- Blok erişimi ve yüz doğrulama (`W2`): eşya kullanımının dönüşü tikin bakışıyla bit bit aynı ve bloğa tıklamanın
  imleci bakışın o bloğun outline'ına girdiği yerde, girebileceği yüzde, menzilde ve araya blok girmeden (`use-aim`,
  görev #60) yapıldı; kırma paketlerinin bloğu ve yüzü de aynı seçimden. Kırma ilerlemesi (`W1`, `break-time`, görev #61):
  bitiş, client'ın her çarpanın en büyük değeriyle float toplamı 1'e ulaşmadan gelemez; alet kurallarının etiketleri
  client'ın sunucudan aldıklarıyla (`update_tags`, `ClientTags`, görev #62; hareket kontrolü de etiketler motorunkilerden
  başka olabildikçe iddia etmez); yerde olmayış (÷5) client'ın kendi `onGround` bayrağıyla, sahte cevaplar ve araya
  girebilen paketler dışında sayılır (görev #63). Yapıldı. Yerleştirme (`W3`): blok tahminlerinin numaraları client'ın
  kendi sayımıyla (`prediction-sequence`, görev #64; yeni dünyada 1'den) yapıldı. Yerleştirilen bloğun durumunu sunucu
  kendisi hesaplar (`BlockPlaceContext`: tıklama ve oyuncunun sunucudaki dönüşü); ikisi de `use-aim` ile tikin seçimine
  ve bakışına bağlı, bu yüzden ayrı bir kontrol gerekmez. Hareket kontrolü client'ın kendi koyduğu bloğu da bilir
  (görev #95): bir bloğa kullanım, sonucu kesinse dünya replikasına işlenir; kesin değilse iddia eskisi gibi biter. Kesin
  sayılması için tikin her başlangıç durumunda şunların hepsi gerekir: oyuncu inşa edebilir (hayatta kalma ya da
  yaratıcı); hiç `cooldown` gelmemiş ve olay kaybolmamış; elde, envanterin her durumunda, tek durumlu tam küp koyan düz
  bir blok eşyası var ve yığın son ayarlanışından beri yapılan kullanımlardan sonra boşalmamış; bloklar yeri belirliyor
  (tıklanan blok etkileşimsiz ve yer değiştirmiyor, hedef yer değiştirilebilir, komşular tepkisiz ya da güncellemeleri
  bloklarını değiştirmiyor, çim ve kum gibi: `BlockStates`'in sınıftan okunan beş bayrağı, gerçek client'tan dökülür ve
  sunucuyla karşılaştırılır; bloklar kullanımın geldiği andaki haliyle okunur, sonra gönderilen hiçbir şey client'a ondan
  önce ulaşamaz); yerleştirmeyi engelleyen bir varlık (`blocksBuilding`: canlılar, tekneler, vagonlar, düşen blok, TNT, end
  kristali; eşyalar, küreler ve oklar değil) yakında değil; oyuncunun kutusu ya her durumda hücrenin yolunda (kullanım
  başarısız olur, hiçbir şey değişmez) ya da hiçbirinde (blok konur). Konan durumu client, o kullanımın onayını işleyene
  kadar tutar, sonrasında sunucununkini. Gerçek client'ın kulesinde 15 kullanımın 15'i çözüldü, CI en az 8'ini ister.
  Boş elle ya da etkileşimli bloklara yapılan kullanımlar henüz çözülmez.
- **Kapsamın asıl kaldıracı, koşarken yeniden tutunmak (görev #102):** iddia kaybedildikten sonra hareket kontrolü
  eskiden yalnızca oyuncu durunca yeniden tutunurdu (`settleAnchor`: 12 tik tuşsuz, konum aynı, yerde); her kayıptan sonra
  tipik boşluk 23 tik, oyuncu durmadan devam edince çok daha uzundu. Koşma çapası (`runAnchor`) düz zeminde aynı tuşlarla,
  dönüşle ve koşma durumuyla 20 tik koşan oyuncuyu durmasını beklemeden yakalar. Client'ın tiki yatay hızı
  `v -> (v + a) * g` ile değiştirir; bu, yuvarlamanın monoton tuttuğu ve her aralığı daraltan bir eşlemedir. İlk iki
  gönderilen konumu veren hızların aralığı motorun kendi adımıyla ikiye bölünerek bulunur. Uçlar her gönderilen konumdan
  adımlanır, her adım bir sonraki konumla tutarlı olmalıdır; uçlar tek bir double'da buluşunca hız client'ınkidir.
  Ardından motor en az üç gönderilen konumu bit bit vermelidir. Eksenler ayrı ayrı aranır: client oyuncunun 0,003'ün
  altındaki yatay hızını iki ekseniyle birlikte sıfırlar, aralık bu bölgeye değerse çapa kurulmaz. Tam bir eksen boyunca
  koşu çapa vermez (karşı eksendeki hız sıfıra doğru yarılanır, tek bir double'a inmez). Zıplamalar da kapsanır (görev
  #103): pencere client'ın yerde durduğu bir tikte başlar, iki uç kendi dikey durumlarıyla adımlanır ve her tikte
  client'ın yüksekliğini ve zemin bayrağını vermelidir; havada aralık tik başına 0,91 küçüldüğü için sprint-zıplayan bir
  koşu iki üç saniye sürer (pencere 80 tik). Gerçek client'ta yürüyüş, koşu ve sprint-zıplama bölümlerinin üçünde de çapa
  kuruldu; client'ın kendi durumu her açıklanan tikte hipotezlerdeydi.
  Kazı tahminleri (görev #104): client bir bloğu kırınca (`destroyBlock`: `setBlock(pos, sıvısı, 11)`) komşularına da
  şekil ve komşu güncellemesi yapar ve değişenleri onaya kadar tutar; replika bu yüzden kazılan konumla birlikte altı
  komşusunu da client'ın tahmini sayar. Tepki vermeyen komşu durumunu korur, bloğunu koruyan (çimen) kendi
  durumlarından birini alır; kendi kodu olan bloklarda (`BlockStates.DIG_HOOKED`: `attack`, `playerWillDestroy`,
  `destroy`; kapılar, yataklar, kızıltaş cevheri) komşular bilinmez. Hayatta kalma modunda `START_DESTROY_BLOCK`, blok
  hava değilse ve `getDestroyProgress` 1'e ulaşırsa bloğu hemen kırar; aksi hâlde yalnızca kazıyı başlatır. İlerleme,
  `break-time` kontrolünün en büyük çarpanlarla hesapladığı üst sınırla (`Digging`) 1'in altındaysa, o başlangıç hiçbir
  bloğu değiştirmemiş sayılır. Saldırı tuşu basılı yürüyen oyuncu artık her başlattığı kazıda izini kaybetmiyor.
  Kazıyı bitiren `STOP_DESTROY_BLOCK` (görev #105) hayatta kalma modunda (macera ve izleyici `blockActionRestricted`
  ile, yaratıcı başka yoldan kırar), `instabuild` kapalıyken (`Item.canDestroyBlock` geçer) ve elde hata ayıklama çubuğu
  yokken (kendi `canDestroyBlock`'u olan tek eşya) bloğu sıvısının bloğuna çevirir: hava ya da su kaynağı. Bloğun kendi
  kancası olmamalı ve kırılabilir olmalı (her `GameMasterBlock` kırılamaz; ikisi de Paper verisiyle sınandı). Client bu
  durumu onaya kadar tutar, sonra sunucununkini alır. Tünel kazan oyuncu kazdığı boşluğa yürürken de izleniyor.
- Fiziğe dayananlar: kritik vuruş (`C7`), topuz (`C8`). İkisini de sunucu kendi oyuncu durumundan hesaplar
  (`Player.canCriticalAttack`: `fallDistance > 0`, yerde değil, koşmuyor...; topuzun hasarı `fallDistance`'tan); o durum
  client'ın hareket paketlerinden gelir. Sahte kritik ya da sahte düşüş, ya aynı tikte fazladan hareket paketi
  (`tick-framing`) ya da hiçbir vanilla client'ın gönderemeyeceği konum veya `onGround` bayrağıdır (`movement`, yaya
  motorunun kapsamında bit bit). Elytra ile süzülme (bit bit, client'ın CPU'sunun `Math.cos`'u dahil) ve havai fişek
  roketinin itmesi motorda, dünya sınırı da (sabit ve lerp'li, client'ın tikleriyle), toz kar da (düşüşe, ayağın
  yüksekliğine, shift'e ve client'ın envanterinden izlenen deri botlara göre; botla tırmanma, donma hızın
  özniteliğiyle). Tekne (`AbstractBoat.tick`, oyuncunun sürdüğü, binişteki interpolasyonu dahil) motorda, gerçek client'ın 834 tikiyle bit bit; `movement` kontrolü sürülen tekneyi binişten itibaren izler (`BoatRide`: gerçek client oturumunda 834 tikin hepsi iddia edildi ve açıklandı). At (eşek, katır, iskelet ve zombi at; `AbstractHorse.tick`: şaha kalkma sayacı, su, ruh kumu, zıplama, basamak ve duvar çarpışması) motorda, gerçek client'ın 725 tikiyle bit bit; `movement` kontrolü sürülen atı binişten itibaren izler (`HorseRide`: gerçek client oturumunda 375 tik iddia edildi ve açıklandı, 0 açıklanamayan; binek zıplamasının gücü tuştan doğrulanır; binişte süren interpolasyon da: yarım blok ışınlanan atla gerçek client'ta bit bit). Domuz (havuçlu olta; hızlanmayı client kendisi sayar: `ItemSteering`) ve strider (çarpık mantarlı olta; lavın sabit şekli üstünde durur, lavda yüzer, karada boğulup yavaşlar: client her tik kendisi belirler) da `HorseRide` ile izlenir. Kontrol edilemeyen bir araçta (vagon, başka oyuncu, binilmeyen mob) gönderilen `MoveVehicle`, `PaddleBoat` ya da binek zıplaması kanıttır. Riptide'sız trident bırakmak iddiayı bitirmez (gücü sunucu tarafında büyülerden hesaplanır); riptide'lı trident suda ve yağmurda değilken kullanılamaz, oradan riptide gibi fırlamak bulgudur. Happy ghast (koşumlu; bakış boyunca uçar, yer çekimi yok) da `HorseRide` ile izlenir; eyersiz (koşumsuz) bineğe binilmişken sürücü paketi de kanıttır. Nautilus (eyerli ve evcil; bakış boyunca yüzer, suda yer çekimsiz, sıvı itmez; binek zıplaması bakış boyunca atılma, 40 tik bekleme: beklemede atılma kanıttır) da `HorseRide` ile izlenir. `can_float_while_ridden` varlık etiketi de vanilla'ya bağlandı. Deve (eyerli; at gibi sürülür, binici koşarken 0.1 hızlı, binek zıplaması düzlemde bakış boyunca ve yukarı atılma, 55 tik bekleme; ayakta ve duruş geçişi bitmişken: oyun saati için `SetTime` artık protokolde ve kayıtta) da `HorseRide` ile izlenir. Suda riptide (en az 10 tik kullanım, güç ve su: bakış boyunca itme, yerde 1.2 kaldırma, 20 tik dönme saldırısı; poz yalnızca sunucunun bayrağıyla; dönerken süpürülen kutuda hiçbir varlık yok sayılmaz) motorda ve takipçide: gerçek client'ta iki bırakış bir önceki tikten bit bit, 40 dönme tiki eşit, takipçi bırakışları ve 36 dönme tikini açıkladı. Yağmurda (gök ve biyom bilinmez), süresi bilinmeyen kullanımda ya da yakında varlık varken iddia biter. Mızrağın hamlesi yalnızca sunucuda koşar ve client'a `SetEntityMotion` olarak gelir (izleniyor; `MovementCheckTest`): gerçek client'ta iki dürtmenin iki hamlesinden sonra takipçi client'ın tikini hamlenin hızıyla açıkladı, 0 açıklanamayan. Sunucunun koyduğu dönüş (`PlayerRotation`) artık iddiayı bitirmez: client'ın tikin dışında hemen gönderdiği yanıt akıştaki yerinden bulunup tikin dışında tutulur (`RotationReplies`); gerçek client'ta iki dönüşün yanıtı vanilla hesabıyla bit bit tuttu, takipçi ikisinden sonra da açıkladı.

## Faz 4 — Doğrulama ve veri

- **Regresyon kaydı ve replay kapısı** (`VAL-10`, kritik): CI kayıtları saklanır. Her kontrol
  sürümü bunların hepsinde yeniden oynatılır. Canlı ve replay eşitliği kapıdır. Yapıldı: [regression/](../regression/README.md)
  kümesi ve `RegressionReplayTest` (her derlemede bütün kontroller, 0 kanıt ve 0 reddedilen aday; ortasına yarım blok
  adım konan oturumu hareket kontrolü bulur). Tekne interpolasyonu hatasının oturumu kümede: düzeltmesiz kapı kırılır.
- **Meşru davranış kataloğu** (`E1`, `DATA-01`, `VAL-13`): vanilla seçenekleri, erişilebilirlik
  yolları, izinli makrolar. Gerçek client senaryo matrisi. Başladı: [katalog](LEGITIMATE-BEHAVIOUR.md). Kare başına
  birden çok tik (kare başına 4,6 tike kadar), otomatik zıplama, fare dönüşleri, sunucunun dönüşüne cevap, menü ve
  kalkan sınandı: 0 vaka. Sınanmayanlar katalogda sayılıdır.
- **Paylar** (`VAL-4`): her kanıt, dürüst trafiğin sınıra ne kadar yaklaştığını raporlar. Sınırı olan üç kontrol için
  yapıldı (`attack-reach`, `break-time`, `client-clock`). Paylar `/whynotac stats`'ta ve `ReplayCost`'ta raporlanır,
  tekrar oynatma kapısı negatif payı reddeder. Değerler [analiz README'sinde](../whynotac-analysis/README.md).
- **Saat varsayımı** (`VAL-3`): sunucu saatinin kayması izlenir. Yapıldı: monoton saat, son on dakikada duvar saatiyle
  karşılaştırılır (`ServerClock`). Fark %0,5'i aşınca `client-clock`'un bulguları reddedilir; değer `/whynotac stats`'ta
  raporlanır. Aynı makinenin iki saatinin birlikte yanılması görülmez.
- **Test teknikleri** (`TEST-01`–`TEST-04`, tamam): `ValidationSuiteTest` (rastgele IEEE-754/paket fuzzing,
  240 durumluk özellik tabanlı `ActionPolicy` & `Margins` yasaları, temiz/hileli deterministik simülasyon),
  `CheatDetectionAndBypassTest` (tüm 12 kontrol için sentetik hile tespiti, atlatma/Gap sınırları,
  etkisizleştirme/`SecondVerifier` akışı ve 240 FPS / 10s donma / toggle-sprint uç meşru davranışları),
  `MutationResilienceTest` (`TEST-03`: güvenlik eşiklerinde sınır/operatör mutasyon direnci) ve
  `AiRegressionCalibrationTest` (`AI-03`: gerçek `regression/*.wnrec` oturumlarıyla baz çizgi kalibrasyonu).
- **Soundness notları** (`POLICY.md`, tamam): tüm 14 kontrol + `design-probe` için normatif bilgi sınırları,
  varsayımlar, muafiyetler ve atlatma sınırları [SOUNDNESS.md](SOUNDNESS.md) dosyasında belgelendi.
- **Canlı Hile ve Etkisizleştirme E2E + Dağıtım Rehberi** (`DATA-02`, `PROD-14`, tamam): `tools/e2e/run_cheat_e2e.sh`
  gerçek Paper 1.21.11 üzerinde `ARMED` + `mitigations: true` ile `CANCEL_IMPOSSIBLE_HIT` ve `SETBACK_POSITION`
  davranışını canlı doğrular; operatör profilleri (`deploy/`), [OPERATOR-GUIDE.md](OPERATOR-GUIDE.md) ve
  [UPGRADE-GUIDE-PROD14.md](UPGRADE-GUIDE-PROD14.md) eklendi. Sahip onaylı izole `--network=none` gerçek açık kaynak
  hile istemcisi ölçümü (`DATA-02`, [`cheat-corpus/real/`](../cheat-corpus/real/README.md)) tamamlandı: `26/27` (`%96,3`
  TPR, `Wurst v7.57` `13/13`, `Meteor 1.21.11-86` `13/14`, `1` dürüst FN `meteor-killaura.wnrec`, `0` hata;
  `RealCheatCorpusReplayTest`).

## Faz 5 — Karar ve uygulama

- **Bağımsız yeniden doğrulama** (`VER-05`, `VER-06`, tamam): `SecondVerifier` izole bir `SessionRegistry`
  ve taze replika üzerinden `P-A` bulgularını asenkron olarak yeniden oynatır; iki bağımsız `P-A` grubu
  yoksa otomatik geçici ban öncesinde doğrulama zorunludur.
- **Kanıt sertifikaları** (`VER-07`, tamam) ve **yanlış ban bütçesi defteri** (`VER-08`, tamam).
- **Uygulama hattı** (`VER-12`, `CFG-01`, tamam): `CircuitBreaker`, `/whynotac killswitch|circuit`,
  doğrulanmış `VerdictConfig` (`verdict:` ayar bloğu), titreşimli/gecikmeli `BanWaveQueue` (`verdict.ban-wave-delay-seconds`,
  çalıştırma zamanı sertifika ve güvenlik kapısı yeniden doğrulamasıyla) ve `PaperVerdictBridge`
  (`HIDE_INFORMATION` Anti-ESP gizleme, `NEUTRALIZE`, `KICK`, `TEMP_BAN`) `ActionPolicy` altında çalışır.
- **Depolama** (`STO-01`–`STO-03`, `PROD-13`, tamam): değiştirilemez hash zincirli + HMAC-SHA256
  `AuditLedger`, `buildTag` bağlamı, atomik `SubjectProfileStore` (GDPR `forget` uyumlu), kalıcı AI baz
  çizgisi ve yeniden başlatmalar arası `FalseBanBudget` kalıcılığı (`StorageManager`).
- **İnceleme ve itiraz** (`ADM-02`, `VER-15`, tamam): `ReviewWorkflow` iki farklı inceleyici gerektiren
  dört-göz onay/itiraz akışı, `/whynotac review|audit` ve çevrimdışı `WhyNotAC.jar audit|explain` araçları.
- **Yapay zekâ** (`AI-00`–`AI-05`, tamam): `whynotac-ai` (`BehavioralFeatureExtractor`, `AccountBaselineModel`,
  `DesignProbeEngine` + canlı `LiveProbeDriver` yem sondaları `DESIGN_STATISTIC`/`D`, `EValueProcess` Ville
  eşitsizliği altında) yalnızca vaka önceliği ve cezasız sonda yürütür; doğrulanmış temiz oturumları diske ve ağa eşitler.

## Faz 6 — İşletme ve dağıtım

- **Tedarik zinciri:**
  - ~~CI action'ları SHA'ya sabitlenir, en az yetkili token kullanılır (`REL-01`).~~ Yapıldı.
  - Gradle bağımlılıkları doğrulanır (`REL-02`). Ertelendi: çevrimdışı doğrulama meta verisi Paper'ın dev bundle'ını
    kapsamıyordu (CI bağımlılıkları indirirken doğrulama başarısız olur); bundle'ın imzalı sağlama toplamları
    eklenebildiğinde açılacak.
  - Sürümler imzalı ve tekrarlanabilir olur, SBOM eklenir (`REL-03`, tamam): zaman damgasız deterministik arşivler,
    `generateSbom` (CycloneDX 1.5 SHA-256 SBOM) ve `.github/workflows/release.yml` üzerinde SLSA build provenance attestation.
- **Gözlemlenebilirlik** (`OBS-01`, tamam): `HealthModel` (`GREEN`/`DEGRADED`/`CRITICAL`, EWMA `TickCost.recentWallMicros`),
  `MetricsExporter` (OpenMetrics/Prometheus `/whynotac metrics` + opsiyonel loopback HTTP `/metrics` & `/health`),
  durum geçişi bekçisi (`HealthWatchdog`) ve `/whynotac health` / `/whynotac stats` devrede.
  Performans hedefi gerçek arazide oyuncu başına < 1 ms/s (görev #27): paylaşılan `PingLedger`, `settledBlockState`,
  `Colliders.blocks` statik hızlı yolu ve önbelleklerle iç içe tekrar oynatma (`ReplayCost interleaved`, 42.908 tick)
  **26.225 ns/tick** (~0,52 ms/s analiz) düzeyinde; 20 ve **100 sentetik protokol botlu** (resmî vanilla istemci değil) güncel canlı Paper + JFR yük testlerinde (`100/100`
  bot bağlı, 4.809/4.809 `IN_REACH`, `0` dinleyici hatası, `0` kayıp olay, `casesOpened=0`) analiz CPU payı
  0,0512 (20 bot) / 0,345 çekirdek (100 bot), heap `600 KB` / `3,40 MB` (çıkış sonrası `0`) ve **`GREEN`** sağlık doğrulandı.
- **Ağ** (`NET-01`, `NET-22`, tamam): `whynotac-velocity` eşlik eklentisi + `NetworkEnvelope` /
  `PaperNetworkBridge` (`whynotac:bridge` HMAC-SHA256 imzalı proxy-arka uç kenar beyanı ve yalnızca doğrulanmış
  kimliklerle sunucular arası profil/karar eşitlemesi) çalışır; gerçek çok-süreçli Velocity 3.4.0 + Paper 1.21.11 E2E testleri
  `tools/e2e/run_proxy_e2e.sh` ve CI `e2e-proxy` işiyle doğrulanır.

## Faz 7 – Faz 19 — İleri Mühendislik, Sertleştirme, Zayıflık Kapatma ve Tam Kapsam Yol Haritası (Tamamlandı)

Faz 1 – Faz 6 çekirdeğinin üzerine inşa edilen; `MovementTracker` kapsamının 3 resmî 1.21.11 istemci regresyon kaydında (`42.908` toplam tik) **`EXPLAINED / (EXPLAINED + NO_CLAIM)` = `41.675 / 41.700` (`≈ %99,94`)**, **`EXPLAINED / tüm tikler` (`UNTRACKED` dâhil) = `41.675 / 42.908` (`≈ %97,13`; P4 iki-tikli `teleportAnchor` ile `UNTRACKED` `1.945 -> 1.256 -> 1.208`; tam gerçek-istemci parkurunda `18.973 / 20.849 ≈ %91,0 -> 19.146 / 20.849 ≈ %91,8` (bindiği araç oyuncuyu itmez/çarpışmaz; bırakılan araç son `MoveVehicle` konumunda), 2026-11-28 CI kaydı)**, `0 UNEXPLAINED` düzeyine çıkarılması, 23 kontrol (`VelocityCheck` v5, `PacketBoundsCheck` v4, `UseSlowdownCheck` v4, `TransactionOrderCheck` v2 `skipped`/`duplicate`, `PingSpoofCheck` v3, `BlinkBurstCheck`, `ReachDistributionCheck`, `InventoryActionCheck`, `TimerBalanceCheck`, `InteractAtBoxCheck`), `ClientEntities` taşma önleyici `mergeableCoarse` zarf birleştirmesi, `ClientWorld` su-içi (`waterlogged`) ve tuzak kapısı (`_trapdoor`) yerleşimleri, `LiveProbeDriver` polimorfik rastgele yem sondaları, `WhyNotAcVelocityPlugin` çevrimdışı hedef kuyruğu + `CovarianceSummarySync`, `PaperVerdictBridge` ana-thread oklüzyon bütçesi + simülasyon setback, `SecondVerifier` bellek-içi halka tamponu, kalıcı `ban-wave-queue.jsonl`, çık-gir korelasyon hafızası, `MetricsExporter` Bearer auth, `AlertStreamExporter` sınırlı kuyruk/retry, `AuditLedger` `#checkpoint` döndürme, `verifyDependencyIntegrity` (`REL-02`), kendi yazdığımız **sentetik** senaryo ve `.wnrec` korpusları (`BenchmarkRunner` — gerçek hile istemcisi kaydı değildir) ile Faz 18–19 zayıflık kapatma raporu için bkz.:

- **[ROADMAP-PHASE-7-12.md](ROADMAP-PHASE-7-12.md) — Faz 7 – Faz 19 Ayrıntılı Teknik Yol Haritası**
- **[2026-11-21 Derin Zayıflık ve Eksiklik Analizi ve Kökten Çözüm Raporu](reviews/2026-11-21-weakness-analysis.md)**

## Sahibin kararını bekleyenler

| Konu | Neden önemli | Kaynak |
|---|---|---|
| Sürüm stratejisi: yalnız 1.21.11 mi, sonraki sürümler de mi? | Hedef sürüm yaşlanıyor; her sürüm fiziğin yeniden doğrulanması demek | Zayıflık #14, `PROD-14` |
| Satış ve lisans | Minecraft EULA'sı ve dağıtım kanalları satışı ve gizlemeyi sınırlar; hukuk görüşü gerekir | Zayıflık #15, `PROD-9`, `PROD-11` |
| Davranışsal profil (hesap devri, alt hesap bağlama) | Büyük olasılıkla özel nitelikli (biyometrik) veri; öneri: yapılmasın | `PROD-4` |
| Otomatik ceza | Anlamlı insan incelemesi, itiraz edilebilir açıklama gerekir | `PROD-5`, `PROD-19` |

## Denetimden kapatılanlar

| Madde | Çözüm |
|---|---|
| Zayıflık #1, #4, #6–#10, #12, #13 | [Zayıflık analizi, durum bölümü](reviews/2026-10-06-weakness-analysis.md) |
| `ROB-01` boş çerçeve | Kenar, boş çerçeveyi oyunun decoder'ı gibi yok sayar (`WireObserver`) |
| `F1`, `F3`, `F4` replikalar | Varlık, dünya, envanter ve öz-oyuncu replikaları (Faz 2b-3, 2b-5–2b-8) |
| `PHY-A9` gerçek client doğruluk kaydı | `tools/realclient` javaagent kaydedicisi |
| `C1` erişim (ilk P-A) | `attack-reach` (Faz 2b-8), kutular görev #37 |
| `REL-01` CI sabitleme | Her action bir commit'e sabit (yorumda o anki etiketi var); token yalnızca okuyabilir |
| `PROD-1`, `PROD-2`, `PROD-3` vakalar ve günlükler | `/whynotac privacy` kayıtları ve vakaları birlikte kapsar. Vaka saklama süresi saatte bir uygulanır, sahipsiz dosya kalmaz. Günlüklerde IP adresi yok |
