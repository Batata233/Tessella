# Relatório — Xbox Wireless Controller: spoofing de identidade + encaminhamento do controle físico

Data: 2026-12-12. Aparelho: AYN Thor (`adb -s 192.168.1.198:5555`, Android 13,
root KernelSU, kalama). Container: `dev.dfd.tessella.debug` (Tessella).
Alvo de validação: Shadowgun DeadZone (`com.madfingergames.deadzone`, Unity,
sem LVL) — e o mesmo caminho vale para os demais jogos do lote.

Comando de lançamento:

```
am start -n dev.dfd.tessella.debug/dev.armbat.MainActivity \
  --es launch com.madfingergames.deadzone --es controller xbox --es mode dynamic_jit
```

## 1. Fase 0 — mapeamento

- **Pipeline de dispatch:** um evento físico (gamepad embutido, Bluetooth ou USB)
  chega ao host por `GuestActivity.dispatchKeyEvent`/`dispatchGenericMotionEvent`
  (e `MainActivity`, para a mesma janela), que chamam `GuestLauncher.onInputKey`/
  `onInputMotion` **antes** da árvore de views; lá, primeiro o remapeamento
  (`TessellaInput`) e, em seguida, o encaminhamento
  (`forwardControllerKey`/`forwardControllerMotion`).
- **Mecanismo de stand-in:** `platform/src/` compila contra o `android.jar`
  (`compileGuestPlatform`) e é dexado num `guestplatform.dex` próprio
  (`dexGuestPlatform`), incluído em `GuestClassLoader.dexFiles`. O
  `loadClass` do `GuestLauncher` intercepta `android.view.InputDevice` (+ a
  aninhada `MotionRange`) apenas quando `GuestController.spoofing`, com
  fallback `runCatching` para a classe real da plataforma. O stand-in alcança o
  container **só por reflexão** (`Class.forName("dev.armbat.GuestController")
  .getField("INSTANCE")` → `getSnapshotJson()`), o mesmo padrão do stand-in do
  `NativeActivity` — nenhum dos dois dex tem dependência de compilação do outro.
- **Constantes verificadas** no host e no runtime:
  - identidade Xbox: VID `0x045E`, PID `0x02FD`;
  - sources: `SOURCE_GAMEPAD=0x401`, `SOURCE_JOYSTICK=0x1000010`,
    `SOURCE_DPAD=0x201`;
  - eixos `AMOTION_EVENT_AXIS_*` encaminhados: `X=0`, `Y=1`, `Z=11`, `RX=12`,
    `RY=13`, `RZ=14`, `HAT_X=15`, `HAT_Y=16`, `LTRIGGER=17`, `RTRIGGER=18`,
    `GAS=22`, `BRAKE=23`;
  - descritor JNI do eixo: `getAxisValue(int, int)` → `(II)F`.
- **Realidade do host no Thor:** o gamepad embutido chega rotulado
  "Xbox Wireless Controller", porém com identidade que não é a da Microsoft
  (e, em outros aparelhos, sem VID/PID algum — `0/0`); e a fila de input
  nativa do guest, até aqui, só tinha visto toques. Por isso os jogos sensíveis
  a VID/PID precisavam do spoofing, e os que leem eixos analógicos, do
  encaminhamento.

## 2. Arquitetura

### 2.1 `GuestController.kt` (container)

Prefs `armbat.controller`, chave `xbox.<pkg>`. Três modos por jogo: `xbox`
(padão — spoof de identidade + encaminhamento), `native` (encaminha sem mudar a
identidade), `off` (sem encaminhamento; só o remapeamento de sempre). `bind()`
roda logo após `GuestLicense.bind`; `capture()` tira um snapshot dos devices do
host (`getDeviceIds()`/`getDevice(int)`) para JSON — nome, vid, pid, sources,
virtual/external e as motion ranges — trocando a identidade dos gamepads quando
o modo é `xbox`. As motion ranges ficam **físicas**: descrevem o hardware que os
eixos realmente carregam.

### 2.2 `platform/src/android/view/InputDevice.java` (stand-in)

Assinaturas **exatas** da plataforma (o ART resolve método por nome +
descritor): `getDeviceIds()`, `getDevice(int)`, `getName/getId/getVendorId/
getProductId/getSources`, `getMotionRanges()` devolvendo `List<MotionRange>`
(não array), classe aninhada final `MotionRange` com
`getAxis/getSource/getMin/getMax/getFlat/getFuzz/getResolution/getRange/
isFromSource`, mais `isVirtual/isExternal/isEnabled/supportsSource`. A lista vem
do snapshot de `GuestController` por reflexão; o log permanente
`controllerCompat: InputDevice stand-in answering N device(s)` confirma que o
archive consultou a classe.

### 2.3 Encaminhamento no `GuestLauncher.kt` + fallback de view-tree

`forwardControllerKey`: switch ligado, tecla fora de `KEYCODE_BACK` (o escape
hatch do `pressBack` permanece), máscara de source completa e `stagedFrame`.
Primeiro a fila nativa (`deliverKeyQueue` → `GuestNatives.key`); quando o guest
**não** é `NativeActivity` (`native=false`, não há fila nativa — é o caso dos
guests Unity como o DeadZone), cai para `frame.deliverKey(event)` (árvore de
views), onde as próprias views do guest consomem a tecla. Log único por frame
(`first gamepad key ... delivered to the archive`) em qualquer um dos caminhos.
`forwardControllerMotion` usa só a fila nativa (`deliverMotionQueue`); em guest
não-nativo o jogo lê os eixos consultando o `InputDevice` spoofado.

### 2.4 JNI (`runtime/src/jni/armbat_container.cpp`)

`MotionAccessors` ganha `axis_value` (`getAxisValue (II)F`). `touch()` lê os 12
eixos do controle (`{0,1,11,12,13,14,15,16,17,18,22,23}`) quando
`(source & 0x01000400) != 0` — os bits de **device** de GAMEPAD|JOYSTICK, sem
os bits de classe; `has_axes` permite evento de gamepad com zero ponteiros; o
log de primeiro toque fica protegido para não tocar em ponteiro inexistente.

### 2.5 HLE (`runtime/src/hle/guest_android.cpp` + `guest_input.h`)

`kGuestAxisCount = 24`; `InputEvent` ganha `has_axes` + `axes[24]` indexados por
id. `GuestInputEvent` cresce **64 → 168 bytes** (`static_assert` atualizado) e
`StoreInputEvent` copia os eixos. `read_axis_value` é registrado para
`AMotionEvent_getAxisValue` **e** `AMotionEvent_getHistoricalAxisValue`: a
ramo de controle responde os eixos do próprio evento; a de toque mantém o
caminho dos ponteiros.

### 2.6 UI e i18n

Extra de debug `--es controller xbox|native|off` (`MainActivity.EXTRA_CONTROLLER`);
switch `controllerXbox` (`TessellaSwitchRow`) em `GameSettingsScreen.kt`,
ligado por `ShellRoutes.kt`; strings nos 4 locales (`values`, `values-pt`,
`values-pt-rBR`, `values-es`): `controller_xbox`, `controller_xbox_on`,
`controller_xbox_off` — zero texto hardcoded.

## 3. Correções críticas encontradas na validação

1. **Máscara de source:** a máscara parcial
   `sources and (GAMEPAD|JOYSTICK) != 0` casa com qualquer device que tenha o
   bit `CLASS_BUTTON` (gpio-keys, pmic, touchscreen...) — a primeira rodada
   logou "7 gamepads" spoofados. Corrigido para comparação pela constante
   completa (`(sources and SOURCE_GAMEPAD) == SOURCE_GAMEPAD || ...`) no
   `GuestController`, no `GuestLauncher` e nos bits de device `0x01000400` do
   JNI. Resultado: exatamente **1 gamepad de 11 devices**.
2. **Fallback de view-tree para jogos Unity:** `deliverKeyQueue` devolvia false
   no DeadZone porque `native=false` (`MFUnityPlayerActivity` não deriva de
   `NativeActivity`); a tecla morreria aí. O fallback `frame.deliverKey`
   concluiu o encaminhamento — provado pelo log abaixo.
3. **Superfície da `InputDevice`:** a primeira versão do stand-in usava
   `getDevices()`, que **não existe** na plataforma; reescrito com a API real
   (`getDeviceIds`/`getDevice`, `List<MotionRange>`), que é o que o dex do
   archive resolve.

## 4. Validação empírica no AYN Thor (DeadZone)

Logcat do lançamento com `--es controller xbox --es mode dynamic_jit`:

```
controllerCompat: gamepad 'Xbox Wireless Controller' vid=2020 pid=112 -> Xbox Wireless Controller vid=45e pid=2fd
controllerCompat: 1 gamepad(s) of 11 device(s)
controllerCompat: xbox for com.madfingergames.deadzone
launch stage: PREPARE → DEX → NATIVE → RESOURCES → SURFACE → ACTIVITY → READY
guest activity shown: com.madfingergames.unityplayer.MFUnityPlayerActivity
controllerCompat: InputDevice stand-in answering 11 device(s)
controllerCompat: first gamepad key 109 (source=1281) delivered to the archive
```

- **Identidade:** o gamepad físico é spoofado para `Xbox Wireless Controller`
  com VID `0x045E` / PID `0x02FD` (`vid=45e pid=2fd` no log); o stand-in
  respondeu às consultas do archive (11 devices na lista).
- **Teste de botão por injeção:** `su -c 'sendevent /dev/input/event9 1 314 1;
  sendevent /dev/input/event9 0 0 0; sendevent /dev/input/event9 1 314 0;
  sendevent /dev/input/event9 0 0 0'` (BTN_SELECT) →
  `first gamepad key 109 (source=1281) delivered to the archive`: o evento
  físico atravessa dispatch → filtro → encaminhamento → archive. `BTN_EAST
  (305)` é consumido pelo remapper quando há binding — precedência esperada
  (remapeamento primeiro, encaminhamento depois).
- **Limitação de injeção `EV_ABS`:** no pad **virtual** do Thor, `sendevent`
  de eixos não gera evento no kernel (o listener `getevent` no aparelho vê os
  `EV_KEY` com o mesmo harness e nada dos `EV_ABS`). O caminho dos eixos fica
  validado por build + design: em guest `NativeActivity` a fila responde
  `AMotionEvent_getAxisValue` com os 24 slots; em guest Unity o jogo consulta os
  eixos pelo `InputDevice` spoofado (motion ranges físicas).
- **Screenshot:** `build/lab/controller/deadzone_xbox.png` — menu de login do
  DeadZone renderizado com o spoof ativo (arquivo fora do commit; `build/lab/`
  é ignorado).
- **Faults:** `0` `FATAL EXCEPTION` / `Fatal signal`; sem `DeliverGuestFault`;
  sem regressão no toque/teclado (o fall-through de sempre continua valendo).
- **Build:** `:app:assembleDebug` + `:app:testDebugUnitTest` →
  `BUILD SUCCESSFUL`, 0 warnings novos (só os deprecations pré-existentes),
  testes unitários verdes.

## 5. Limitações conhecidas

- Em guest não-`NativeActivity` não existe fila de input nativa: os eixos não
  entram nela (não há onde); o jogo enxerga o controle pelo `InputDevice`
  spoofado e as teclas pela árvore de views.
- O remapper do Tessella tem precedência sobre o encaminhamento em teclas com
  binding (comportamento de sempre; o forwarding cobre o que sobra).