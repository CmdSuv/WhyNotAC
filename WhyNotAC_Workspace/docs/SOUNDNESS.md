# Kontrollerin Soundness Notları (`POLICY.md` § Yaşam Döngüsü)

Bu belge, `whynotac-analysis` (ve `whynotac-ai` tasarım deneyleri) içindeki her kontrolün **`docs/POLICY.md`** kapsamındaki normatif **soundness** sözleşmesini belgeler:

- **Matematiksel / Protokol Dayanağı:** Decompile edilmiş Minecraft **1.21.11** (protokol 774) istemci kodu üzerinden sabitlenen kural.
- **Zorunlu Varsayımlar:** Kanıt geçerliği için sağlanması gereken ortam/gözlem koşulları.
- **Bilgi Sınırı ve Dışlanan Durumlar (`NO_CLAIM`):** Replikaların sınırlayamadığı hâllerde yanlış-pozitif üretmemek için iddianın çekildiği sınırlar.
- **Atlatma / Geri Çekilme Sınırı:** Bilinen kaçınma pencereleri ve bunlara karşı etkisizleştirme / ikincil kontrol kapsamı.

> **Kabul edilebilirlik önkoşulu (`AdmissibilityTracker`):** Çoğu kontrol yalnızca kenarda (`WIRE`/`WIRE`), yerel 1.21.11 (`NATIVE_PROTOCOL=774`), çeviricisiz (`TRANSLATOR=none`), `TRANSACTION_ORIGIN=CLIENT`, Bedrock dışı (`!GEYSER_LOCAL`) ve pencere içinde `Gap` / `Untranslatable` olmayan aralıklarda kanıt üretir.
> (`transaction-order`, `timer-balance`, `ping-spoof`, `blink-burst` ve `packet-bounds` seçili çeviri-güvenli alt kuralları (`non-finite-movement`, `invalid-pitch`, `invalid-hotbar-slot`, `self-interaction`) `evaluateTranslatorSafe` ile çalışır; `client-clock` sıkı yerel `774` kabul edilebilirliğine ek olarak `ServerClock` sapmasının `<= %0,5` olmasını şart koşar.)

---

## 1. Hızlı Özet Matrisi

| Kontrol ID | Sınıf | Bağımlılık Grubu | Bilgi Sınırı / Pay | Etkisizleştirme (`NEUTRALIZE`) | Derin Teknik Ayrıntı |
|---|---|---|---|---|---|
| `attack-reach` | `P-A` | `ATTACK_REACH` | `EPSILON = 1e-4` blok, tüm göz & hedef kutu kümesi | `CANCEL_IMPOSSIBLE_HIT` | [Aşağıda §2.1](#21-attack-reach-p-a) |
| `attack-aim` | `P-M` | `RAYCAST_AIM` | Tikin tüm gözlerinden tüm olası kutulara ışın & kesin blok | `CANCEL_IMPOSSIBLE_HIT` | [Aşağıda §2.2](#22-attack-aim-p-m) |
| `use-aim` | `P-M` | `RAYCAST_AIM` | Tikin bakışı (`UseItem` bit-tam), `BlockClick` imleç/yüz/engel | `CANCEL_IMPOSSIBLE_BLOCK_ACTION` | [Aşağıda §2.3](#23-use-aim-p-m) |
| `break-time` | `P-M` | `BLOCK_TIMING` | Float toplam `1.0F` sınırı (`0` tolerans; en büyük çarpanlarla) | `CANCEL_IMPOSSIBLE_BLOCK_ACTION` | [Aşağıda §2.4](#24-break-time-p-m) |
| `tick-framing` | `P-M` | `CLOCK_AND_FRAMING` | Tik başına 1 hareket + eşlenmiş teleport/dönüş/araç yanıt token'ı | `NONE` (otomatik değil; opt-in `KICK`) | [Aşağıda §2.5](#25-tick-framing-p-m) |
| `client-clock` | `P-M` | `CLOCK_AND_FRAMING` | `SLACK_TICKS = 22.0`, `DRIFT = %1` (`ServerClock <= %0,5`) | `NONE` (opt-in `KICK`) | [Aşağıda §2.6](#26-client-clock-p-m) |
| `transaction-order` | `P-M` | `CLOCK_AND_FRAMING` | `MAX_TICKS_AFTER_KEEPALIVE = 12`; tek TCP akışı + `PacketProcessor` sırası + `skipped`/`duplicate` (v2) | `NONE` (opt-in `KICK`) | [Aşağıda §2.7](#27-transaction-order-p-m-v2) |
| `action-grammar` | `P-M` | `PACKET_GRAMMAR` | `handleKeybinds` -> `tickEntities`, saldırı/STAB sonrası `Swing`, açık menü | `NONE` (opt-in `KICK`) | [Aşağıda §2.8](#28-action-grammar-p-m) |
| `prediction-sequence` | `P-M` | `PACKET_GRAMMAR` | `BlockStatePredictionHandler` seviye aralığı `[levelsLow, levelsHigh]` | `NONE` (opt-in `KICK`) | [Aşağıda §2.9](#29-prediction-sequence-p-m) |
| `packet-bounds` | `P-M` | `PACKET_GRAMMAR` | Sonlu hareket, `|pitch| <= 90°`, hotbar `0..8` + tekrarlı slot, `entityId != selfId`, imleç `[-1, 2]`, `ContainerClick` yuva/tuş, `PlayerCommand`/`ChunkBatch` | `NONE` (opt-in `KICK`) | [Aşağıda §2.9b](#29b-packet-bounds-p-m) |
| `velocity-response` | `P-A` | `MOVEMENT_PHYSICS` | Tam `0.6x0.6` ayak-izi üstü açık `AIR`, zincirli pre-ack `WindCharge` `Explosion` birikimi, dikey (`0%` & `< %65`), durağan yatay (`0%` & `< %45`), 2. tik gecikmeli yatay durdurma (`< %15`), ground-strafe yatay (`>= 0.28`, `- 0.16`) ve Jump-Reset korumalı ağır yatay (`>= 0.44`, `- 0.36`, v5) | `SETBACK_POSITION` | [Aşağıda §2.9c](#29c-velocity-response-p-a-v5) |
| `inventory-protocol` | `P-M` | `PACKET_GRAMMAR` | `OpenScreen` olmadan `containerId > 0`, `ContainerClick` sonrası `ContainerClose` gelmeden aynı tikte eylem/yürüme | `NONE` (opt-in `KICK`) | [Aşağıda §2.9d](#29d-inventory-protocol-p-m) |
| `interact-at-box` | `P-M` | `RAYCAST_AIM` | `INTERACT_AT` yerel vektörü hedef varlığın `EntitySizes` + `pickRadius + 0.25` zarfı içinde | `NONE` (opt-in `KICK`) | [Aşağıda §2.9e](#29e-interact-at-box-p-m) |
| `use-item-state` | `P-M` | `PACKET_GRAMMAR` | Tik-içi sıra (v1) + tikler-arası kalkan/dürbün (v2) + garantili tüketilebilir ilk `24` tik (v3) + `PingLedger` onaylı `SetHealth(food < 20)` PvP yemekleri NoSlow (v4) | `NONE` (opt-in `KICK`) | [Aşağıda §2.9f](#29f-use-item-state-p-m-v4) |
| `timer-balance` | `S` | `CLOCK_AND_FRAMING` | `>= 4` döngü yavaş (`<= 15` TPS) + hızlı (`>= 24.5` TPS) osilasyon (çeviri güvenli) | Yasak (`NONE`) | [Aşağıda §2.9g](#29g-timer-balance-ping-spoof-ve-blink-burst-s--asla-cezalandırmaz) |
| `ping-spoof` | `S` | `CLOCK_AND_FRAMING` | Duraksamasız (`<= 150 ms` tik) `>= 15` örnek `+200 ms` şişirme veya 60 sn'de `>= 2` kez saldırı anında asimetrik/simetrik `>= 120 ms` düşüş (v3, çeviri güvenli) | Yasak (`NONE`) | [Aşağıda §2.9g](#29g-timer-balance-ping-spoof-ve-blink-burst-s--asla-cezalandırmaz) |
| `blink-burst` | `S` | `CLOCK_AND_FRAMING` | `>= 3` tekrarlı savaş/yerleştirme destekli sessizlik (`>= 350 ms`) + hızlı yığın boşaltımı (`>= 6` hareket tiki `<= 80 ms`, çeviri güvenli) | Yasak (`NONE`) | [Aşağıda §2.9g](#29g-timer-balance-ping-spoof-ve-blink-burst-s--asla-cezalandırmaz) |
| `movement` | `P-M` | `MOVEMENT_PHYSICS` | Bit-tam 1.21.11 çarpışma + hipotez kümesi (`≤ 64`), `PlatformCos` oturum kilidi, `fastPostActionAnchor`, çok-hücreli blok tahminleri | `SETBACK_POSITION` | [Aşağıda §2.10](#210-movement-p-m) |
| `click-pattern` | `S` | `STATISTICAL_SIGNALS` | 40 tik CPS eşiği (`50`/`80`), 60 aralıklı `stdDev ≤ 0,14` / periyot-2,3 | Yasak (`NONE`) | [Aşağıda §2.11](#211-click-pattern-s) |
| `aim-pattern` | `S` | `STATISTICAL_SIGNALS` | `25°` sıçrama / `0,015°` `stdDev` / düşük entropi / kafes bozulması / 2. türev doğrusal takip (`|ddYaw| <= 0.02°`, v3) | Yasak (`NONE`) | [Aşağıda §2.12](#212-aim-pattern-s) |
| `reach-distribution` | `S` | `STATISTICAL_SIGNALS` | `>= 40` standart hayatta kalma vuruşunda `median > 2.94`, `>= %85` `[2.92, 3.0001]` bandında ve `stdDev < 0.025` | Yasak (`NONE`) | [Aşağıda §2.12b](#212b-reach-distribution-s--asla-cezalandırmaz) |
| `container-timing` | `S` | `STATISTICAL_SIGNALS` | `10` tikte ≥ `10` ayrı sandık yuvası / `14` tıklamada `stdDev ≤ 0,10` | Yasak (`NONE`) | [Aşağıda §2.13](#213-container-timing-s) |
| `scaffold-pattern` | `S` | `STATISTICAL_SIGNALS` | `22°` yerleştir-geri-dön / `12` blok sabit ritim / robotik Eagle-SafeWalk eğilme makrosu / aktif yaw dönüşlü pitch kilidi (v2) | Yasak (`NONE`) | [Aşağıda §2.13b](#213b-scaffold-pattern-s--asla-cezalandırmaz) |
| `design-probe` | `D` | `STATISTICAL_SIGNALS` | Ville eşitsizliği (`e-process ≥ 1 / alpha`) rastgele yem sonda deneyi | Yasak (`NONE`; `HIDE_INFORMATION` izinli) | [Aşağıda §2.14](#214-design-probe-d) |

---

## 2. Kontrol Bazlı Soundness Sözleşmeleri

### 2.1 `attack-reach` (`P-A`)
- **Dayanak:** Decompile 1.21.11 `GameRenderer.pick` + `Minecraft.startAttack` (`AttackReach.java`, `AttackReachCheck.java`). Vuruş seçimi (tikin başındaki el eşyası) ve vuruş kontrolü (tikin hotbar tuşlarından sonraki eli) ayrı ayrı değerlendirilir; tüm `(pick, check)` çiftlerinin izin verdiği maksimum erişim (`entity_interaction_range` veya `attack_range` bileşeni) ile göz zarfı-hedef kutu mesafesi kıyaslanır.
- **Bilgi Sınırı / Pay:** Karşılaştırma payı `EPSILON = 1.0E-4` blok (`double` yuvarlama farkı). Pay (`VAL-4`): `allowed - distance`.
- **Varsayımlar:** İstemci `1.21.11` saldırı seçim/doğrulama kurallarını uygular; oyuncu ve hedef son bilinen veya sınırlanabilen pozisyon/boyut penceresindedir.
- **Dışlanan Durumlar (`NO_CLAIM`):** Kendine vuruş; creative veya spectator olasılığı (`mayBeCreativeOrSpectator`); araç/başka kamera/bilinmeyen göz (`eye == null`); elde bilinmeyen menzil/eşya (`Reach.UNKNOWN`); hedef yok/bilinmiyor/seçilebilir değil (`pickable == 0`); son konumdan sonra piston/shulker kutusu itmesi (`MOVER_BLOCKS_MARGIN = 2`) veya yakında shulker varlığı (`SHULKER_RADIUS = 12.0`).
- **Atlatma / Sınır:** Kısa süreli hız/blink saklamasında bile tüm olası hedef ve göz penceresinin dışına çıkan ilk vuruşta yakalar (`SecondVerifier` ile tekrar doğrulanır ve `ARMED` modda `CANCEL_IMPOSSIBLE_HIT` uygular).

### 2.2 `attack-aim` (`P-M`)
- **Dayanak:** Decompile 1.21.11 `GameRenderer.pick` + `ProjectileUtil.getEntityHitResult` (`AttackAim.java`, `AttackAimCheck.java`). Vuruşun tikteki bakış (`TickLook`) ışını, vuruşun sahip olabileceği hiçbir poz gözünden hedefin hiçbir kutu durumuna değmiyorsa (`off-aim`) ya da araya kesin durduran tam/kısmi outline bloku giriyorsa (`through-blocks`) ihlal üretilir.
- **Bilgi Sınırı:** `attack_range` eşyalarında `yRotLast` (kafa yaw'ı) olasılığı ayrı ayrı sınanır; duvar engeli yalnızca `certainOutlineHit` ile kesin durduran bloklarda (ve saldırı sonrası `acknowledgements` değişikliklerinden bağımsız) ileri sürülür.
- **Dışlanan Durumlar:** `AttackReachCheck` kapsam çekilme nedenlerinin tamamı (`eye`, `target`, `creative/spectator`, `reach unknown`, piston/shulker itmesi), ayrıca bakışın henüz kesinleşmediği teleport/binek geçiş tikleri (`TickLook`).
- **Atlatma / Sınır:** Tikin sonuna kadar bakışı geciktiren silent-aim'ler `ClientTickEnd`'de çözülür; birden fazla varlığa tek bakışla vuran KillAura anında elenir.

### 2.3 `use-aim` (`P-M`)
- **Dayanak:** `MultiPlayerGameMode.useItem`, `useItemOn`, `startDestroyBlock`, `continueDestroyBlock` (`UseAimCheck.java`, `BlockClick.java`). `UseItem` dönüşü tikin `TickLook` dönüşüyle bit bit eşleşmelidir; `UseItemOn` ve `START`/`STOP_DESTROY_BLOCK` ise blok outline'ı, girilen yüz, imleç koordinatı ve engelleyici bloklarla uyumlu olmalıdır.
- **Dışlanan Durumlar:** `TickLook` bilinmediğinde (binek sürüşü veya aktif teleport/rotasyon penceresi), elde `attack_range` eşyası varken blok tıklamaları, dünya sınırı çarpışmaları, spectator modu ve `AttackReachCheck` itme istisnaları (`mayHaveMoved`). `ABORT_DESTROY_BLOCK` kazılan bloğu taşıdığı için yargılanmaz.
- **Atlatma / Sınır:** Scaffold / air-place / yanlış yüz yerleştirme (`face` / `cursor` / `blocks`) ihlalleri `ARMED` modda `CANCEL_IMPOSSIBLE_BLOCK_ACTION` ile iptal edilir.

### 2.4 `break-time` (`P-M`)
- **Dayanak:** Decompile 1.21.11 `MultiPlayerGameMode` (`BreakTimeCheck.java`, `Digging.java`). Başlatılan kırmanın bitişi (`STOP_DESTROY_BLOCK`), her tikteki tüm çarpanların (haste/conduit/mining fatigue efektleri, `block_break_speed`, su altı göz kontrolü, `certainlyOffGround` -> `÷ 5`, client tag'leri `ClientTags`) olası **en büyük** değerleriyle hesaplanan IEEE-754 `float` toplamı `1.0F`'a ulaşmadan gönderilemez.
- **Bilgi Sınırı / Pay:** `0` ek tolerans (`maxProgress - 1.0F`); IEEE-754 float toplamının monotonluk özelliği kesindir.
- **Dışlanan Durumlar:** Blok durumu bilinmeyen/oturmamış chunk, üzerinde önceki blok tahmini veya devam eden başka blok eylemi bulunması, yama yapılmış/bilinmeyen alet eşyası, kazı hızı efekti penceresinin belirsizliği, creative/spectator modu.
- **Atlatma / Sınır:** Bir tik bile erken kırma yakalanır; ancak hileci her tick kazı durdurup başlatarak (no-slow break değil, yarım bırakma) anlık kırılmayan blokta iptal ederse ilerleme kesilmez ama kırma tamamlanmaz.

### 2.5 `tick-framing` (`P-M`)
- **Dayanak:** `LocalPlayer.sendPosition` / `LocalPlayer.tick` ve `Minecraft.tick` (`TickFramingCheck.java`, `MoveReplies.java`). İki `ClientTickEnd` arasında vanilla istemci en fazla **1** normal hareket paketi gönderebilir; ayrıca eşleşen `AcceptTeleportation(id)` sonrası ilk `PosRot` cevabı, beklemedeki sunucu `PlayerRotation` token'ı kadar `Rot`-only yanıt ve varlık ışınlanma (`entityTeleport`) token'ı kadar `PosRot` yanıtı muaf tutulur.
- **Bilgi Sınırı:** `MAX_TOKENS = MoveReplies.MAX_TOKENS`; yanıtların `onGround`/`horizontalCollision` bayraklarına bakılmaz (gereksiz yanlış-pozitifi önlemek için yalnızca şekil + ID eşlenir). Paket varışında yargılanır; dolayısıyla istemcinin `ClientTickEnd` göndermeyi bırakması kaçış sağlamaz.
- **Dışlanan Durumlar:** İlk `ClientTickEnd` görülmeden önceki bağlantı başlangıcı; `MoveReplies.saturated()` taşma durumu; kabul edilemez pencere (`Gap`/çevirici/kaybedilmiş olay).
- **Atlatma / Sınır:** Ekstra hareket paketini ekstra `ClientTickEnd` içine gizlemeye çalışan client'ları doğrudan `client-clock` yakalar.

### 2.6 `client-clock` (`P-M`)
- **Dayanak:** `Minecraft.runTick(true)` + `DeltaTracker.advanceTime` + `PacketProcessor.processQueuedPackets` (`ClientClockCheck.java`). İstemci saat sıçraması/donma sonrasında kare başına en fazla `min(10, m)` tick koşup fazlasını atar; bir frame içindeki ping drenajı dikkate alındığında iki transaction yanıtı (`i` ve `j`) arasındaki `ClientTickEnd` sayısı sunucu saati üzerinde $(r_j - s_i) \cdot (1 + 0.01) / 50\text{ ms} + 22$ sınırını aşamaz.
- **Bilgi Sınırı:** `SLACK_TICKS = 22.0`, `DRIFT = 0.01` (%1 — normal kuvars saat hatasının ~100 katı).
- **Varsayımlar:** İstemcinin monoton saati gerçek zamandan %1 içinde ve sunucu saati `ServerClock` duvar saatinden %0,5 içinde çalışır (`VAL-3`).
- **Dışlanan Durumlar:** `ServerClock` %0,5 kayma sınırını aştığında aday reddedilir (`clock.trusted() == false`).
- **Atlatma / Sınır:** `%1` altı mikro-timer (`1.005x`) kasten %1 kuvars payının altında kalır (algoritmik sınır). `+5%` (`~30 sn`) ve `+50%` (`~1,5 sn`) timer deterministik yakalanır; ağ gecikmesi/donma sıçramaları 22 tick payı nedeniyle sıfır yanlış pozitif üretir.

### 2.7 `transaction-order` (`P-M`, v2)
- **Dayanak:** Tek sıralı TCP akışı + `PacketProcessor.processQueuedPackets()` + `TransactionTracker` (`SecureRandom` 32-bit kimlikler, `[-32768, 32767]` dışı) (`TransactionOrderCheck.java` v2).
  1. `ping-after-later-teleport-accept`: Aynı ana iş parçacığı drenajında işlenen önceki `Ping` yanıtı, kendisinden sonra gönderilen bir `PlayerPosition` için dönen `AcceptTeleportation` paketinden sonraya kalamaz.
  2. `ping-delayed-past-keepalive`: Ağ iş parçacığında işlenen `KeepAlive` yanıtı döndüğünde aynı TCP akışında önündeki `Ping` zaten sokete girmiştir; aktif karedeki en fazla 10 yetişme tick'i + 2 yazma-sırası payı (`MAX_TICKS_AFTER_KEEPALIVE = 12`) içinde `Pong` dönmelidir.
  3. `skipped-transaction`: Aynı oyun oturumu içinde (`Login`/`Respawn`/`Gap` olmadan) daha önce ağ kenarından gönderilmiş bir WhyNotAC `Ping` yanıtlanmadan daha yeni bir WhyNotAC `Ping`'in yanıtlanması (`Acknowledged.skipped() > 0`) sıralı TCP üzerinde vanilla 1.21.11 için imkânsızdır.
  4. `duplicate-transaction`: Aynı oturumda daha önce yanıtlanmış veya atlanmış (`remembered`) bir WhyNotAC 32-bit rastgele `Ping` kimliğinin ikinci kez ya da FIFO sırası dışında yeniden yanıtlanması (`DUPLICATE_TRANSACTION`) vanilla 1.21.11 için imkânsızdır.
- **Dışlanan Durumlar:** `PlayerLoaded` öncesi, `Login`/`Respawn`/`Gap` sıfırlamaları (geçmiş bekleyen/hatırlanan kimlikler temizlenir), diğer eklentilere ayrılan `[-32768, 32767]` aralığı ve kabul edilemez pencereler.
- **Atlatma / Sınır:** Seçici `Pong` tutma, atlama, yeniden sıralama veya tekrar oynatma girişimlerini 1–12 tick içinde deterministik `P-M` olarak yakalar.

### 2.8 `action-grammar` (`P-M`)
- **Dayanak:** `Minecraft.handleKeybinds` -> `level.tickEntities()` -> `ClientTickEnd` sırası (`ActionGrammarCheck.java`, `MenuScreen.java`).
  1. Spectator değilken her `ATTACK` ve her `STAB` sonrasında (ağ iş parçacığının `KeepAlive`/`ChunkBatchReceived` cevapları hariç) gelen ilk paket `Swing(MAIN_HAND)` olmalıdır.
  2. Tikin kendi hareket paketinden sonra (`MoveReplies` yanıtları hariç) aynı tik içinde saldırı/etkileşim/kullanım/kazı/bırakma/hotbar eylemi gelemez.
  3. Sunucunun kesin açtığı bir menü (`MenuScreen`) ekrandayken eylem veya yatay yürüme tuşu (`W/A/S/D`) gönderilemez.
- **Dışlanan Durumlar:** Spectator saldırısında el sallamama istisnası; sunucuya `toggleSprint`/`toggleCrouch`/auto-jump tuşlarının (`jump`, `sneak`, `sprint`) ekran altında tutulması.

### 2.9 `prediction-sequence` (`P-M`)
- **Dayanak:** `MultiPlayerGameMode.startPrediction` + `BlockStatePredictionHandler.currentSequenceNr++` (`PredictionSequenceCheck.java`). Tahminlenen paketler (`UseItemOn`, `UseItem`, `START_DESTROY_BLOCK`, `STOP_DESTROY_BLOCK`) sıradaki numarayı (veya yeni dünya oluşmuşsa `1` sayısını) taşır; tahminlenmeyen eylemler (`ABORT_DESTROY_BLOCK`, bırakma, el değiştirme, STAB) `0` taşır.
- **Dışlanan Durumlar:** İlk paket öncesi, `Gap` / kayıp olay veya `UNKNOWN` eylem görüldüğünde seviye takibi sıfırlanır.

### 2.9b `packet-bounds` (`P-M`, v4)
- **Dayanak:** Decompile 1.21.11 `ServerboundMovePlayerPacket`, `Entity.turn`, `MultiPlayerGameMode.ensureHasSentCarriedItem`, `Inventory.isHotbarSlot`, `ProjectileUtil.getEntityHitResult`, `ServerboundUseItemOnPacket`, `AbstractContainerMenu.doClick`, `PlayerCommand` ve `ChunkBatchReceived` kuralları (`PacketBoundsCheck.java` v4).
  1. `non-finite-movement`: `MovePlayer`, `MoveVehicle` veya `UseItem` içinde `NaN` / `±Infinity` koordinat veya açı.
  2. `invalid-pitch`: Sunucu aralık-dışı veya göreli pitch göndermemişken `MovePlayer` (rotasyonlu) veya `UseItem` içinde `|pitch| > 90.0001°` (Derp/Headless/Pitch-Flip).
  3. `invalid-hotbar-slot` ve `duplicate-hotbar-slot`: `SetCarriedItem` yuvasının `0..8` dışına çıkması veya tek bir `MultiPlayerGameMode` ömründe (`Login`/`Respawn`/`Gap` olmadan) ardışık aynı yuvanın tekrar gönderilmesi (NoSlow/SilentSwitch slot-spam).
  4. `self-interaction`: `InteractEntity` paketinin oyuncunun kendi `selfId` varlık kimliğini hedeflemesi.
  5. `invalid-block-cursor`: `UseItemOn` vuruş noktasının sonlu olmaması veya blok imleç ofsetinin `[-1.0001, 2.0001]` zarfı dışına çıkması.
  6. `invalid-container-slot`, `invalid-container-swap`, `invalid-container-button`: `ContainerClick` yuva indeksinin `< -1 && != -999` olması veya `SWAP` (`0..8`, `40`), `THROW` (`0..1`), `PICKUP_ALL` (`0`), `QUICK_CRAFT` (`0..2`, `4..6`, `8..10`) tuş sınırlarının aşılması.
  7. `command-entity-mismatch`, `invalid-command-data`, `invalid-chunk-batch-rate`: `PlayerCommand` kimlik/veri sınırı (`START_RIDING_JUMP` `0..100`, diğerleri `0`) ve `ChunkBatchReceived` hız sınırı (sonlu ve `> 0`; `ChunkBatchSizeCalculator.getDesiredChunksPerTick()` istemci tarafında üst sınır koymadığından `> 64` serbesttir, `[0.01, 64]` kırpması sunucudaki `PlayerChunkSender.onChunkBatchReceivedByClient` tarafından yapılır).
- **Dışlanan Durumlar:** `Login` öncesi (`selfId < 0`), sunucunun aralık-dışı veya göreli `PlayerPosition`/`PlayerRotation`/`TeleportEntity` gönderdiği pencereler (`invalid-pitch` için), `Login`/`Respawn`/`Gap` sıfırlamaları (`duplicate-hotbar-slot` için) ve kabul edilemez pencereler.

### 2.9c `velocity-response` (`P-A`, v5)
- **Dayanak:** `SetEntityMotion(vy >= 0.12)` ve zincirli `WindCharge` / `Explosion(playerKnockback)` sonrası ping onayı alındığında yerde duran (veya havada zincirli WindCharge zıplaması alan), uçmayan/ölü olmayan, özel yerçekimi/ölçek/levitasyon/yavaş-düşme etkisi taşımayan ve tam `0.6x0.6` hitbox ayak izinin üstü (`dy = 0..2`) oturmuş `AIR` olan survival/adventure oyuncunun dikey yükselişini sıfırlayan (`ignored-vertical-knockback`) veya `%65` eşiğinin altında kısmi bastıran (`partial-vertical-knockback`) istemciler ile kesin yukarı bileşenli (`effVy > 0.0`, çünkü vanilla `Player.maybeBackOffFromEdge` `movement.y <= 0` iken eğilen oyuncuyu kenarda yatayda sıfırlar), eğilmesiz (`!hadShiftInputSinceKb`) ve `3x3x3` açık havada yatay itkiyi bastıran veya 1. tikte kabul edip 2. gözlenen hareket tikinde tam destekli standart zeminde sıfır girdiyle `< %15` düzeyine aniden durduran (`delayed-horizontal-knockback`) istemciler (`VelocityCheck.java` v5):
  - Durağan / hareket-zıplama-eğilme girdisi olmayan oyuncuda karşı-itki `0` olduğundan `max(0.08, horizMag * 0.45)` altı hem `%0` (`ignored-horizontal-knockback`) hem kısmi (`%1..%44`, `partial-horizontal-knockback`) bastırmayı kanıtlar.
  - Yalnızca yatay yürüme/strafe girdisi olup zıplama/eğilme tuşu basılmadığında (`!hadJumpInputSinceKb && !hadShiftInputSinceKb`, dolayısıyla `LivingEntity.jumpFromGround()` `0.20` koşu-zıplama patlaması tetiklenemezken) tam küp destekli standart sürtünme (`FULL_BLOCK`, `friction=0.6F`, `speedFactor=1.0F`) ve varsayılan hızda `horizMag >= 0.28` için `max(0.08, horizMag - 0.16)` tabanı uygulanır.
  - Zıplama girdisi aktifken (`hadJumpInputSinceKb && !hadShiftInputSinceKb`) vanilla PvP **Jump-Reset** (`0.20` koşu-zıplaması + `0.13` normal zemin girdisi = `0.33`) karşı-itkisini `0` FP ile korumak için tam küp destekli standart sürtünme (`FULL_BLOCK`, `friction=0.6F`, `speedFactor=1.0F`, `soul_soil` hariç), varsayılan hız (`movement_speed <= 0.1301`, `speed` efekti yok) ve `horizMag >= 0.44` altında `horizMag - 0.36` tabanı uygulanır.
- **Dışlanan Durumlar:** Onay öncesi kenardan adım atıp düşme (`y < baseY`), yüksek gecikmede onay öncesi saldırgana doğru yürüyüş (`minPreAckHorizProj` tabanı), yatay itkide `effVy <= 0.0` veya eğilme girdisi (`PlayerInput.shift`, `Player.maybeBackOffFromEdge` koruması), pencere içinde saldırı (`InteractEntity(ATTACK)` -> vanilla `Player.causeExtraKnockback` `0.6x` yatay yavaşlatması), `STAB`/`RELEASE_USE_ITEM` (mızrak Lunge / Riptide), üst üste binen `SetEntityMotion`, piston hareketi (`mayMoveEntitiesIn`), `minecraft:start_configuration`, hitbox kenarına değen tavan/blok, yaratıcı/izleyici/binek/uçuş/ölüm/elytra, varsayılan dışı `minecraft:gravity` / `minecraft:scale`, aktif girdide veya 2. tik frenlemede `minecraft:speed` / özel `movement_speed` / tam küp olmayan veya buz-ruh kumu-bal-slime zemini / `< 0.28` strafe veya `< 0.44` Jump-Reset itkisi, aktif girdili patlama, çakışan/aşağı yönlü patlama ve `Gap`/çevirili pencere.

### 2.9d `inventory-protocol` (`P-M`)
- **Dayanak:** Vanilla `Minecraft.tick()` içinde aynı client tick içerisinde ekran kapatma (`ContainerClose`) olmadan bir `ContainerClick` ardından `InteractEntity`/`UseItem`/`UseItemOn`/blok kırma/koşma başlatma (`action-during-container-click`), yatay hareket tuşu basımı (`walk-during-container-click`, InvWalk/AutoTotem) veya açık bir `OpenScreen`/`MountScreenOpen` olmadan `containerId > 0` üzerine tıklama (`unopened-container-click`) (`InventoryActionCheck.java`).
- **Dışlanan Durumlar:** Sunucu kaynaklı ekran kapama/değiştirme (`ClientPacketListener.handleContainerClose` istemcide `ServerboundContainerClosePacket` göndermeden `clientSideCloseContainer()` çağırır; `Respawn`, ölüm `SetHealth(<= 0)`, `start_configuration`, `open_book`/`open_sign_editor`/`resource_pack_push`/`show_dialog`) için `PingLedger` onayı gelene kadar aynı-tik tıklama kuralları bastırılır; `Respawn` öncesinde açık olan `containerId`'ler `Respawn` sonrası ping onayına kadar `preRespawnContainers` içinde korunur; öz `SetEntityData` index `0` koşma yankısı (`FLAG_SPRINTING`) sonrası ping onayı + 1 tik boyunca `START_SPRINTING` kuralı bastırılır.

### 2.9e `interact-at-box` (`P-M`)
- **Dayanak:** `InteractEntity(INTERACT_AT)` yerel hedef sapmasının (`MultiPlayerGameMode.interactAt`: `hitLocation - entity.position()`), hedef varlığın `EntitySizes` kesin konumlu asimetrik kutu zarfı (`[b.min - pos - pickRadius - 0.25, b.max - pos + pickRadius + 0.25]`) dışına çıkması (`non-finite-interact-at`, `out-of-bounds-interact-at`) (`InteractAtBoxCheck.java`).

### 2.9f `use-item-state` (`P-M`, v4)
- **Dayanak:** `handleKeybinds()` ve `sendPosition()` tik-içi gönderim sırası ile `LocalPlayer.isUsingItem()` tikler-arası kalkan/dürbün, her zaman tüketilebilir eşyalar (`golden_apple`, `potion`, `milk_bucket`, `honey_bottle`, `ominous_bottle`) ve `PingLedger`-onaylı kesin açlık (`SetHealth(food < 20)`) durumundaki yaygın PvP yemekleri (`cooked_beef`, `golden_carrot`, `cooked_porkchop`, `bread`, `cooked_mutton`, `cooked_chicken` — ilk `24` tik) için kullanım sürerken bırakma/el-değiştirme olmadan koşma/saldırı (`UseSlowdownCheck.java` v4).
- **Dışlanan Durumlar:** Açlık onaylı değilken (`food >= 20` veya `SetHealth` beklemede), elde eşya kesin değilken, `minecraft:use_effects` (`LocalPlayer.isSlowDueToUsingItem()` `canSprint` bileşeni) veya `minecraft:blocks_attacks` bileşeni değiştirilmiş eşyalarda, `24` tiki aşan tüketilebilir penceresinde, kullanımın başladığı aynı tikte birden çok birikmiş sağ tıkta (`holdStartedInCurrentTick`: vanilla 1.21.11 `Minecraft.handleKeybinds` `gfj.by` pc `699..739` içinde `while (keyUse.consumeClick()) startUseItem()` döngüsü `player.isUsingItem()` denetlemez ve `LocalPlayer.startUsingItem` `hnh.c` pc `13..20` erken dönerek mevcut kullanımı bozmaz; `10,5 sn` donma gerçek-istemci koşusuyla keşfedildi), sunucu kaynaklı kullanım-durdurucu paket (`OpenScreen`/`MountScreenOpen`/`ContainerClose`/`PlayerPosition`/`Cooldown`/`SetEntityData` index 8=0 veya 6/`EntityEvent`/`GameEvent`) ping onayına kadar yoldayken, `minecraft:start_configuration`, creative/spectator ihtimalinde ve sunucunun oyuncuya kendi `SetEntityData` index `0` (`Entity.FLAG_SPRINTING`, bit 3 = `0x08`) yankısını gönderdiği pencereden sonraki ping onayı + 1 tik geçene kadar (`sprint-while-using`, çünkü `LocalPlayer.shouldStopRunSprinting()` eşya kullanımına bakmaz ve `sendIsSprintingIfNeeded()` bayat yankıda `START_SPRINTING` gönderebilir) iddiadan çekilir.

### 2.9g `timer-balance`, `ping-spoof` ve `blink-burst` (`S` — Asla Cezalandırmaz)
- **`timer-balance` (`TimerBalanceCheck.java`):** En az 4 döngü boyunca yavaşlatma (`<= 15` TPS) ardından hızlı boşaltma (`>= 24.5` TPS) yapan osilasyonlu bakiye zamanlayıcı (`oscillating-timer-balance`).
- **`ping-spoof` (`PingSpoofCheck.java`, v3):** İstemci/sunucu donmalarını (`ClientTickEnd` arası duvar saati `> 150 ms`) otomatik sıfırlayarak `KeepAlive` ağı RTT'sine kıyasla `>= 15` ardışık aktif transaction'da `+200 ms` üzeri gecikmeli `Ping` şişirmesi (`sustained-ping-rtt-inflation`), 60 sn içinde en az `2` ayrı döngüde saldırı anında asimetrik (`combat-rtt-drop`) veya simetrik (`symmetric-combat-rtt-drop`) `>= 120 ms` boşaltma.
- **`blink-burst` (`BlinkBurstCheck.java`, v1):** `>= 3` tekrarlı döngüde duvar saatinde `>= 350 ms` sessiz kalıp hemen ardından `<= 80 ms` içinde `>= 6` hareket tiki ve en az bir savaş/blok eylemi (`InteractEntity.ATTACK` / `UseItemOn`) boşaltan Blink/FakeLag kalıpları (`repeated-combat-blink-burst`). Tekil ağ donmaları ve eylemsiz gecikme sıçramaları `0` FP ile dışlanır. Üç kontrol de `AdmissibilityTracker.evaluateTranslatorSafe` kullanır ve asla otomatik atmaz/yasaklamaz.

### 2.10 `movement` (`P-M`)
- **Dayanak:** Decompile 1.21.11 `OnFoot` + `Colliders` + araç motorları (`Boat`, `Horse`, `ItemSteering`) + `Border` + dünya tahminleri (`whynotac-physics`, `MovementCheck.java`, `MovementTracker.java`, [whynotac-analysis README § movement](../whynotac-analysis/README.md#movement-movementcheck-movementmovementtracker)). Oyuncunun olası durum kümesi (maks. `64` hipotez) `x86_64` ve `AARCH64` JVM `Math.cos` tablo/intrinsic farklılıkları dâhil bit bit ilerletilir; kayıp sonrası durağan çapa (`settleAnchor`), kısa eylem kaybı sonrası `sprintTriggerTime` (`0..max(0, 10 - keylessTicks)`, `Options.sprintWindow` aralığı `0..10`) dallanmalı hızlı çapa (`fastPostActionAnchor`) veya düz/zıplamalı koşu çapası (`runAnchor`) ile yeniden kurulur. Tek-durumlu tam küpler, sütunlar (`_log` vb.), kuru yarım bloklar (`_slab`) ve aynı tür kuru çift-basamak birleştirme (`type=double`), düz kuru merdivenler (`_stairs`), 4-yönlü etkileşimsiz tam küpler (`*_glazed_terracotta`, `carved_pumpkin`, `jack_o_lantern`), açık havada kuru çit/duvar/parmaklık/cam paneller (`_fence`, `_wall`, `iron_bars`, `*_glass_pane`), kuru zincirler (`*_chain`), `end_rod`, hayatta kalma sıfır-sertlikli anında-kırma (`START_DESTROY_BLOCK` -> `slime_block`, `honey_block`, `short_grass`, `torch` vb., `DigPredictions`), blok değiştirmeyen `UseItem` temizlemeleri (`resolveItemUseNoChange`) ve deterministik `water_bucket` / `lava_bucket` / ayrık kaynak `bucket` ışın tahminleri (`bucketPlacement`) izlenmeye devam eder.
- **Ek Alt Kurallar:** Sürücülük olmadan veya kontrolsüz/eyersiz araçta sürücü paketi (`MoveVehicle`/`PaddleBoat`/binek zıplaması), uçamayan durumda `PlayerAbilities`, eşya kullanırken saldırı/yeni kullanım, `PlayerInput` / koşma bayrağı çelişkileri.
- **Dışlanan Durumlar:** Piston/shulker itmeleri, çevresi çarpışabilir varlık yakınlığı (`<= 1,5` blok), `can_float_while_ridden`/etiket belirsizliği (`ClientTags`), çözülmeyen karmaşık blok kullanımı, hipotez sınırı (`> 64`) taşması, `Gap` / sunucu saati veya replika bilinmezliği.
- **Atlatma / Sınır:** Yanlış-pozitif vermemek için iddiadan çekilme alanları geniştir; bu yüzden `ARMED` modda `SETBACK_POSITION` ile birleşik ve `tick-framing`/`client-clock` ile birlikte işletilmelidir.

### 2.11 `click-pattern` (`S` — Asla Cezalandırmaz)
- **Dayanak:** `ClientTickEnd` çerçevelemesiyle TCP birleşmesinden bağımsız tıklama aralığı istatistiği (`ClickPatternCheck.java`, `RunningMoments`).
- **Sinyaller ve Eşikler:**
  - `sustained-cps`: `40` tikte `>= 80` savurma (`40+ CPS`) veya `>= 3` saldırılı `>= 50` savurma (`25+ CPS`).
  - `constant-interval`: `60` ardışık hızlı aralıkta (`mean <= 3.2` tik) `sampleStdDev <= 0.14` (bimodal butterfly için `kurtosis <= -1.4` dışlanır).
  - `macro-periodicity`: `60` aralıkta en az `56/58` periyot-2 veya `55/57` periyot-3 kilitlenmesi.
- **Dışlanan Durumlar:** Kazı ticks (`digging`), `UseItem`/`UseItemOn` ve mızrak dürtmesi (`STAB`) dışlanır. `ActionPolicy` gereği `NEUTRALIZE`, `KICK`, `TEMP_BAN` her koşulda **yasaktır**.

### 2.12 `aim-pattern` (`S` — Asla Cezalandırmaz)
- **Dayanak:** `TickLook` istemci dönüşleri + `MouseTurnModel` ayrık fare kafesi (`AimPatternCheck.java` v3).
- **Meşru Muafiyetler (Önceden Dışlanır):** Elde dürbün (`spyglass`), büyük `|yaw|` ULP çözünürlük kaybı (`ulp > 0.001F`), `±90°` pitch sıkıştırması, binek/teleport/kamera dönüşleri, ve sinematik kamera / gamepad / HiDPI fare (yalnızca savaş dışında kararlı fare kafesi `>= 18/20` oturmuşsa `combat-lattice-break` etkinleşir).
- **Sinyaller:** `hit-and-snapback`, `robotic-tracking`, `low-entropy-aim`, `combat-lattice-break` ve `linear-combat-tracking` (`>= 25` ardışık hareketli savaş tikinde `>= 3` saldırıyla 2. türev `|ddYaw| <= 0.02°` sabit ivmesiz AimAssist takibi). `ActionPolicy` gereği ceza tetiklemez.

### 2.12b `reach-distribution` (`S` — Asla Cezalandırmaz)
- **Dayanak:** Standart hayatta kalma (`allowed == 3.0 ± 0.05`) `InteractEntity.ATTACK` göz-hedef kutu mesafe dağılımı (`ReachDistributionCheck.java` v1). En az `40` standart vuruşta medyan mesafe `> 2.94`, örneklerin `>= %85`'i `[2.92, 3.0001]` sınır bandında ve standart sapma `< 0.025` blok olduğunda (`reach-boundary-clustering`) inceleme uyarısı üretir; doğal `[1.8..2.95]` dağınık PvP `0` FP üretir ve asla cezalandırmaz.

### 2.13 `container-timing` (`S` — Asla Cezalandırmaz)
- **Dayanak:** `ClientTickEnd` çerçevelemesiyle envanter ve sandık tıklamaları (`ContainerTimingCheck.java`).
- **Sinyaller:**
  - `rapid-container-transfer`: Sunucu menüsünde (`containerId > 0`) `<= 10` client tick içinde `>= 10` **farklı** yuvaya (`slot >= 0 && slot != lastSlot`) hızlı aktarım tıklaması (`ChestStealer`).
  - `constant-container-cadence`: `>= 14` ardışık farklı yuva tıklaması aralığında (`1..6` tick, `mean <= 3.5`) `sampleStdDev <= 0.10` tick robotik ritim.
- **Dışlanan Durumlar:** Aynı yuvaya tekrarlı tıklama/sürükleme (`slot == lastSlot`), yuva dışı bırakma (`slot < 0`), creative/spectator ihtimali ve `Gap`/çevirili pencere. `ActionPolicy` gereği asla ceza veya etkisizleştirme tetiklemez.

### 2.13b `scaffold-pattern` (`S` — Asla Cezalandırmaz)
- **Dayanak:** `TickLook` istemci dönüşleri + `PlayerInput` + `UseItemOn` yatay/alt yüz köprü yerleştirmeleri (`ScaffoldPatternCheck.java` v2).
- **Sinyaller:**
  - `place-and-snapback`: `face != BlockFace.UP` olan blok yerleştirmesinde `>= 22°` tek-tik dönüş yapıp `1..2` tik içinde eski bakışa `<= 6°` hatayla geri dönülmesi (`120` tikte `>= 3` tekrar — TellyBridge / snap-Scaffold).
  - `constant-bridge-cadence`: `>= 12` ardışık farklı blok konumuna yatay yerleştirmede (`1..6` tik, `mean <= 4.5`) `sampleStdDev <= 0.10` tik robotik ritim.
  - `eagle-sneak-macro`: `>= 12` ardışık kenar-eğilme köprü yerleştirmesinde sıfır varyanslı (`1` tik ön-eğilme / `2` tik eğilme süresi) SafeWalk/Eagle makrosu.
  - `bridge-pitch-lock`: Aktif yaw dönüşü (`>= 10` dönüş ve `>= 15°` toplam yaw) sürerken `>= 12` yerleştirmede `|dPitch| <= 0.005°` kilitlenmesi (eller-serbest düz GodBridge sıfır yaw hareketiyle `0` FP korunur).
- **Dışlanan Durumlar:** Üst yüze kule çıkma (`BlockFace.UP`), aynı bloğa tekrarlı tıklama (`pos.equals(lastBridgePos)`), binek/teleport/creative/spectator durumları. `ActionPolicy` gereği asla ceza veya etkisizleştirme tetiklemez.

### 2.14 `design-probe` (`D` — Asla Cezalandırmaz)
- **Dayanak:** Rastgele zamanlanan yem sonda (`ProbeScheduler` + `EValueProcess`, `DesignProbeEngine.java`). Ville eşitsizliği altında her yem deneyi sıfır-hipotez çarpışma oranı $p_0$ ile test martingali $M_t = \prod \frac{\text{outcome}}{p_0}$ veya bahis e-süreci biriktirir; yalnızca $M_t \ge 1 / \alpha$ geçtiğinde ve pencere kabul edilebilir olduğunda `DESIGN_STATISTIC` üretir. `LiveProbeDriver` tarafından üretilen yem kimlikleri yalnızca paylaşılan oturum kayıt defteri (`ClientEntitiesTracker.registerDecoy`) üzerinden dövüş/sunucu-sırası görünümünden gizlenir; istemcinin fiziksel olarak çarpışabildiği itici/katı varlık sorgularında (`ClientEntities.mayHavePusherNear`, `pushers`) görünmeye devam eder ve üçüncü taraf eklentilerin yüksek kimlikli (`>= 1.9e9`) varlıkları hiçbir zaman düşürülmez.
- **İzinli Eylemler (`ActionPolicy`):** Yalnızca `ALERT`, `REVIEW` ve (yalnızca `ARMED` modda) `HIDE_INFORMATION`. `NEUTRALIZE`, `KICK` ve `BAN` sınıfsal olarak **yasaktır**.

---

## 3. `ARMED` Terfi Kapısı Kontrol Listesi (`docs/POLICY.md`)

1. Gerçek istemci CI kapısı (Xvfb + XTest resmi `1.21.11` istemcisi) — **Geçti** (5/5 CI işi yeşil).
2. 100 botlu yük testinde `0` yanlış kanıt ve `GREEN` sağlık — **Geçti** (`tools/load/run_load.sh /tmp/wnac-load-100 whynotac 100 30`: sentetik protokol botları — vanilla istemci değil; `100/100` bot bağlı, `4.809/4.809` saldırı `IN_REACH`, `casesOpened=0`, `lostEvents=0`, `listenerErrors=0`, `0,345` analiz CPU çekirdeği, `3,40 MB` heap, yük altında ve sonrasında `GREEN`).
3. Kendi yazdığımız sentetik senaryo/bypass benchmark'ı — **Tamam** (`BenchmarkRunner`: 52/52 sentetik senaryo, 16/16 sentetik `.wnrec` korpusu; gerçek hile istemcisi verisi değildir).
4. Açık kaynak canlı hile istemcileriyle saha tespit oranı (`DATA-02`) — **Ölçüldü ([`cheat-corpus/real/`](../cheat-corpus/real/README.md), sahip onaylı izole `--network=none` Podman + yerel `127.0.0.1` Paper `1.21.11-132`, `SHADOW`):** **26/27 (`%96,3` TPR)** deterministik `P-A`/`P-M` kanıt (`Wurst v7.57`: `13/13` = `%100,0`; `Meteor 1.21.11-86`: `13/14` = `%92,9`, `1` dürüst belgeli FN `meteor-killaura.wnrec`; `0` reddedilen kanıt, `0` dinleyici hatası; `RealCheatCorpusReplayTest` ile çevrimdışı doğrulanır). Sentetik `cheat-corpus/` sonuçlarından ayrı tutulur.
5. Tek yanlış pozitif kanıtta otomatik düşüş (`CircuitBreaker` + `FalseBanBudget`) — **Kodlandı ve mutasyon testleriyle (`MutationResilienceTest`) doğrulandı**.

---

## 4. P0 + P1 Bayt Kodu Sağlamlık Denetim Tablosu (Resmî `1.21.11.jar` + Paper NMS, 2026-11-27)

Tüm 15 kanıt sınıfı (`P-A` / `P-M`) kontrolü resmî SHA-1 doğrulamalı Minecraft `1.21.11.jar` (`javap -c -p`) ve Paper 1.21.11 dev bundle bayt koduna karşı tek tek denetlenmiştir:

| # | Kontrol | Sınıf | Resmî `1.21.11.jar` Kod Yolu | Denetlenen Vanilla Kaynakları | Sonuç |
|---|---|---|---|---|---|
| 1 | `velocity-response` | `P-A` | `Player.maybeBackOffFromEdge`, `Player.attack` → `causeExtraKnockback` (`0.6x` yatay), `Entity.move`, `LivingEntity.jumpFromGround` | `vy=0` kenarda eğilme (`P0-4`), saldırı takası `0.6x` yavaşlatma, yüksek gecikmede ön-ack yürüyüş, üst üste `SetEntityMotion`, mızrak `STAB`/Riptide, piston, `start_configuration`, tam küp destek | **Daraltıldı & Kanıtlandı** (P0-4 + P1-A) |
| 2 | `use-item-state` | `P-M` | `LocalPlayer.sendIsSprintingIfNeeded`, `shouldStopRunSprinting`, `isSlowDueToUsingItem` (`DataComponents.USE_EFFECTS.canSprint()`), `Minecraft.handleKeybinds` (`gfj.by`), `startUseItem` (`gfj.bv`), `LocalPlayer.startUsingItem` (`hnh.c`) | Öz `SetEntityData` index `0` sprint yankısı (`P0-2`), `minecraft:use_effects`/`blocks_attacks` bileşeni, yoldaki sunucu durdurma paketi yarışı (`OpenScreen`/`Cooldown`/`PlayerPosition`), kullanım başlangıç tikinde birikmiş çoklu sağ tık (`while (keyUse.consumeClick()) startUseItem()`, P3-B `10,5 sn` donma gerçek-istemci koşusuyla keşfedildi), `start_configuration` | **Daraltıldı & Kanıtlandı** (P0-2 + P1-B + P3-B) |
| 3 | `packet-bounds` | `P-M` | `ChunkBatchSizeCalculator.getDesiredChunksPerTick` (`hhx`), `PlayerChunkSender.onChunkBatchReceivedByClient`, `MultiPlayerGameMode.ensureHasSentCarriedItem` (`hio.l`), `ClientPacketListener.handleSetHeldSlot`, `FriendlyByteBuf.writeBlockHitResult`, `AbstractContainerMenu.packQuickcraftData` | `ChunkBatchReceived > 64` (`P0-3`), `SetHeldSlot` sonrası `carriedIndex` değişmezliği (bayt koduyla doğrulandı: `hio.l` yalnızca `ensureHasSentCarriedItem` ve yeni `Login`'de yazılır), `start_configuration`, sunucu dışı pitch | **Daraltıldı & Kanıtlandı** (P0-3 + P1-D) |
| 4 | `transaction-order` | `P-M` | `ClientCommonPacketListenerImpl.handlePing` (`PacketUtils.ensureRunningOnSameThread`), `handleKeepAlive` → `sendWhen(!RenderSystem.isFrozenAtPollEvents())` → `sendDeferredPackets()`, `Minecraft.runTick` (`xl.b()` → `min(10, m)` tik) | `KeepAlive` ertelemesi (yalnızca `KeepAlive`'ı geçiktirir, `Pong`'u öne almaz — güvenli), 10 tik/kare yığınlama (`MAX_TICKS_AFTER_KEEPALIVE = 12`), donma (0 tik üretir), `start_configuration` sıfırlaması | **Daraltıldı & Kanıtlandı** (P1-D) |
| 5 | `inventory-protocol` | `P-M` | `AbstractContainerScreen.onClose` → `LocalPlayer.closeContainer` (`ContainerClose`), `ClientPacketListener.handleContainerClose` → `clientSideCloseContainer()` (paket göndermez!), `handleRespawn` | Yoldaki sunucu `ContainerClose`/`Respawn`/ölüm/ekran kaplayan paket yarışı, `Respawn` öncesi açık konteynerlerin `PingLedger` onayına dek korunması, öz sprint yankısı, `start_configuration` | **Daraltıldı & Kanıtlandı** (P1-C) |
| 6 | `attack-reach` | `P-A` | `GameRenderer.pick`, `Minecraft.startAttack`, `Entity.getBoundingBox().inflate(pickRadius)` | Göz zarfı, el + seçim menzili, piston/shulker itmesi, creative/spectator, binek, kayıtlı yem dışlama (`P0-5`) | **Kanıtlandı** |
| 7 | `action-grammar` | `P-M` | `Minecraft.handleKeybinds` → `level.tickEntities()` → `ClientTickEnd`, `MenuScreen` | Ağ iş parçacığı `KeepAlive`/`ChunkBatchReceived` istisnası, spectator saldırı savurmasızlığı, `toggleSprint`/`toggleCrouch`/autoJump tuşları ekran altında muaf, `start_configuration` | **Kanıtlandı** |
| 8 | `tick-framing` | `P-M` | `LocalPlayer.sendPosition`, `LocalPlayer.tick`, `handleMovePlayer`/`handleRotatePlayer`/`handleTeleportEntity` | Eşleşen teleport/rotasyon/araç yanıt token'ları (`MoveReplies`), bayraklara bakılmaması, `start_configuration` sıfırlaması | **Daraltıldı & Kanıtlandı** (P1-D) |
| 9 | `client-clock` | `P-M` | `Minecraft.runTick(true)`, `Minecraft.getTickTargetMillis` (`Math.max(50f, tickRateManager.mspt)`), `DeltaTracker.advanceTime` | `/tick rate > 20` komutunda bile istemci `Math.max(50f, mspt)` ile ≤20 TPS sınırında kalır (bayt koduyla doğrulandı), 22 tik payı + %1 kuvars sapması + `ServerClock <= %0.5` | **Kanıtlandı** |
| 10 | `break-time` | `P-M` | `MultiPlayerGameMode.startDestroyBlock`/`continueDestroyBlock`, `BlockState.getDestroyProgress` | Tüm çarpanların üst sınırı, IEEE-754 float monotonluğu, `ClientTags`, `certainlyOffGround`, `start_configuration` sıfırlaması | **Daraltıldı & Kanıtlandı** (P1-D) |
| 11 | `prediction-sequence` | `P-M` | `MultiPlayerGameMode.startPrediction`, `BlockStatePredictionHandler.currentSequenceNr++` | Yeni seviye sayısı aralığı `[levelsLow, levelsHigh]` (`ClientSelf.levels()`), `Gap`/`Untranslatable`/`UNKNOWN` sıfırlaması | **Kanıtlandı** |
| 12 | `interact-at-box` | `P-M` | `MultiPlayerGameMode.interactAt` (`hitLocation.subtract(entity.position())`), `AABB.clip` | Asimetrik kutu sınırları (`b.min - pos .. b.max - pos`, ör. yana bakan Shulker) + kesin konum zorunluluğu (`s.positionKnown()`) + `pickRadius + 0.25` | **Daraltıldı & Kanıtlandı** (P1-D) |
| 13 | `attack-aim` | `P-M` | `GameRenderer.pick`, `ProjectileUtil.getEntityHitResult`, `ClientWorld.certainOutlineHit` | `TickLook`, `attack_range` kafa yaw'ı (`yRotLast`), piston/shulker, kayıtlı yem dışlama (`P0-5`) | **Kanıtlandı** |
| 14 | `use-aim` | `P-M` | `MultiPlayerGameMode.useItem`/`useItemOn`/`startDestroyBlock`, `BlockClick` | `TickLook` belirsizliği, `attack_range` eşyaları, dünya sınırı, `ABORT_DESTROY_BLOCK` muafiyeti, piston/shulker | **Kanıtlandı** |
| 15 | `movement` | `P-M` | `OnFoot`, `LocalPlayer.aiStep`, `LocalPlayer.tick`, `ClientPacketListener.handleMovePlayer`, `EmptyLevelChunk`, `Options.sprintWindow` (`IntRange(0, 10)`), `LivingEntity.aiStep` (`noJumpDelay = 0` when `!jumping`), `ClientEntities` | `fastPostActionAnchor` `sprintTriggerTime` `0..max(0, 10 - keylessTicks)` dallanması (`P0-1`), iki-tikli mutlak sıfır-hızlı `teleportAnchor` (`P4`: Stage 1 temiz ayakta uzayda veya kesin yüklü olmayan chunk'ta `VOID_AIR` ile `pose`/`stuck`/`support`/sıvı/toz-kar alanlarını sıfırlar, Stage 2 `settledY` dikey hızından (istemci tutmadığı chunk'ta da yerçekimi uygular: `ClientLevel.hasChunk` her chunk için `true`, 1.21.11 bytecode) birebir zemin inişini ve `fallDistance = 0` / `noJumpDelay = 0` doğrulayıp `sprintModifier`, `sprintTriggerTime` ve `usesAtAnchor` dallanır; 3 regresyon kaydında `40.939 -> 41.625 / 42.908` = `%95,41 -> %97,01`, `0 UNEXPLAINED`), yüksek kimlikli eklenti varlıkları + yemlerin `mayHavePusherNear` takibi (`P0-5`), `PlatformCos` oturum kilidi, `MAX_HYPOTHESES = 64`, 640 ms gerçek istemci koşusu (`0` vaka, `0` açıklanamayan tik) | **Daraltıldı & Kanıtlandı** (P0-1 + P0-5 + P4) |
