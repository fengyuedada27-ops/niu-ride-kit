# 在 Android 接入车主登录、云端车况、蓝牙通信和仪表投屏

[项目首页](../README.md) · [使用边界](../DISCLAIMER.md) · [登录弹窗](src/main/java/ridekit/android/LoginDialog.java) · [车主登录与取钥](#车主登录与取钥) · [云端车况](#云端只读车况) · [蓝牙通知](src/main/java/ridekit/android/BleNotifications.java) · [蓝牙鉴权](#蓝牙鉴权) · [只读车况](#原车蓝牙只读车况)

## 构建

使用 JDK 17、Android SDK Platform 35，在仓库根目录运行 `sh check.sh --android`。脚本通过 `ANDROID_HOME` 定位 SDK，运行核心库测试，再编译 Android 组件。它不会安装应用或启动模拟器。

将 `build/niu-ride-kit.jar` 和 `build/niu-ride-kit-android.jar` 一起放到应用模块的 `libs/`。将下列设置合入现有的 `build.gradle.kts`。只使用 Java 核心库时可以省略第二个 JAR。

```kotlin
android {
    compileSdk = 35
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation(files("libs/niu-ride-kit.jar", "libs/niu-ride-kit-android.jar"))
}
```

## 登录与退出

`LoginDialog` 显示接入应用的名称。它检查空输入，提交期间禁止重复点击，支持失败后重试、取消和关闭。接入方实现 `LoginDialog.Submit` 并回传结果。表单本身没有网络请求。需要用本人账号查询绑定车辆时，可直接使用下方的[车主登录示例](#车主登录与取钥)。

```java
import android.app.Activity;
import ridekit.LoginSession;
import ridekit.android.LoginDialog;

final class SignIn {
    final LoginSession session = new LoginSession();
    private LoginDialog form;

    void open(Activity owner, LoginDialog.Submit submit) {
        if (form != null || session.state() != LoginSession.State.SIGNED_OUT) return;
        form = LoginDialog.show(owner, session, submit, () -> form = null);
    }

    void onStop() {
        if (form != null) form.close();
    }

    void logout() {
        onStop();
        session.logout();
    }
}
```

- 在主线程打开表单，在页面停止显示时调用上例的 `onStop()`。可用 `(account, input, result) -> result.accept(false)` 配合虚构输入检查失败和重试界面。
- `submit` 须及时返回，随后可从任意线程调用一次 `result.accept(true)` 或 `result.accept(false)`。密码输入框提交后立即清空，传入的临时字符数组在 `submit` 返回时清零。请勿缓存数组、记录输入或把输入写入日志。
- `LoginSession` 只记录当前状态和版本号。登录成功后，异步操作开始时保存 `long rev = session.revision()`，完成时用 `session.isCurrent(rev)` 检查是否仍属于当前会话。收到过期结果时调用 `session.expire(rev)`，避免旧请求退出新会话。接入方自行处理持久化数据的清理。

## 蓝牙权限

只使用登录弹窗或离线解析时无需蓝牙权限。以下示例适用于前台扫描且不从扫描结果推断位置的应用。声明 `neverForLocation` 可能导致部分广播被系统过滤。请根据实际用途核对 [Android 蓝牙权限说明](https://developer.android.com/develop/connectivity/bluetooth/bt-permissions)。

```xml
<uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30" />
<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30" />
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" android:maxSdkVersion="30" />
<uses-permission android:name="android.permission.BLUETOOTH_SCAN"
    android:usesPermissionFlags="neverForLocation" />
<uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />
```

接入方先取得运行时权限。Android 12 及以上请求 `BLUETOOTH_SCAN` 和 `BLUETOOTH_CONNECT`，Android 8 至 11 扫描时请求精确定位权限。组件不会主动请求权限或开启蓝牙。

## 订阅与断开

`BleNotifications` 的操作和回调都在主线程进行。调用 `startScan()` 开始一次最长 10 秒的扫描。扫描结果可能重复，由接入方展示和去重。等用户确认目标后调用 `connect`，传入已知的服务与通知特征 UUID。不要仅凭广播名自动连接。

下面的示例只适用于调用方已经确认的状态数据流。其他外设应根据各自的格式处理 `notification`，例如将蚂蚁板数据交给 `AntProtocol.append`。

```java
import android.bluetooth.le.ScanResult;
import android.content.Context;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import ridekit.NiuStatus;
import ridekit.android.BleNotifications;

final class StatusStream {
    static BleNotifications create(Context context, Consumer<ScanResult> showDevice,
            BiConsumer<BleNotifications.State, BleNotifications.Problem> showState,
            Consumer<NiuStatus> showStatus) {
        return new BleNotifications(context, new BleNotifications.Listener() {
            final NiuStatus.Decoder decoder = new NiuStatus.Decoder();

            public void stateChanged(BleNotifications.State state, BleNotifications.Problem problem) {
                if (state != BleNotifications.State.LISTENING) decoder.reset();
                showState.accept(state, problem);
            }

            public void found(ScanResult result) {
                showDevice.accept(result);
            }

            public void notification(byte[] bytes) {
                decoder.append(bytes, showStatus);
            }
        });
    }
}
```

1. 用 `StatusStream.create(...)` 创建一个连接实例 `link`，调用 `link.startScan()`。
2. 选定设备后调用 `link.connect(selected.getDevice(), serviceUuid, notifyUuid, true)`。最后一个参数决定是否重连。连接会停止扫描。订阅时只向 CCCD 写入启用通知的标准值，要求特征支持 Notify。
3. 进入 `LISTENING` 后接收通知。每次连接从建立到订阅最多等 12 秒。允许重连时，每次显式连接最多再尝试两次，分别等待 2 秒和 4 秒。权限不足、通道不符或订阅失败时直接结束。
4. 页面停止显示或用户断开时调用 `link.close()`，取消扫描、连接和待执行的重连。下次可重新扫描。不同连接的残留分包不能混用。

## 蓝牙鉴权

[BleSession](src/main/java/ridekit/android/BleSession.java) 适用于接入方持有的 GATT 连接。每次连接先核对目标设备，完成服务发现并订阅对应的通知特征。Android 12 及以上需要 `BLUETOOTH_CONNECT`。使用已订阅的通道选择 `Profile.EA52` 或 `Profile.EA51`。构造时会检查同一服务下的通知、带响应写入和无响应写入能力，不自动切换通道。

每条连接只创建一个会话。把下面的回调合入应用现有的 `BluetoothGattCallback`。在带 `Looper` 的同一线程上创建、发起鉴权、获取写入器和关闭会话，推荐使用 `HandlerThread`。Android 系统回调可以从其他线程转发。期间由 `BleSession` 独占写入队列，外部不要同时写入。

```java
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothProfile;
import android.os.Build;
import java.util.Arrays;
import java.util.function.Consumer;
import ridekit.android.BleJpegWriter;
import ridekit.android.BleTelemetry;
import ridekit.android.BleSession;

final class InstrumentConnection extends BluetoothGattCallback implements AutoCloseable {
    private volatile BleSession session;

    BleSession open(BluetoothGatt gatt, BleSession.Profile profile, Consumer<BleSession.Event> events) {
        if (session != null) throw new IllegalStateException("Use a new connection");
        session = new BleSession(gatt, profile, events);
        return session;
    }

    void authenticate(BluetoothGatt gatt, BleSession.Profile profile, byte[] temporaryKey,
                      Consumer<BleSession.Event> events) {
        try {
            open(gatt, profile, events).authenticate(temporaryKey);
        } finally {
            if (temporaryKey != null) Arrays.fill(temporaryKey, (byte) 0);
        }
    }

    boolean readOnce(Consumer<BleTelemetry> received) {
        return session.readTelemetry(received);
    }

    BleJpegWriter projection(int mtu, Consumer<BleJpegWriter.Result> results) {
        return session.projection(mtu, results);
    }

    @Override public void onCharacteristicWrite(BluetoothGatt gatt,
            BluetoothGattCharacteristic channel, int status) {
        if (session != null) session.onCharacteristicWrite(gatt, channel, status);
    }

    @Override public void onCharacteristicChanged(BluetoothGatt gatt,
            BluetoothGattCharacteristic channel, byte[] bytes) {
        if (session != null) session.onCharacteristicChanged(gatt, channel, bytes);
    }

    @SuppressWarnings("deprecation")
    @Override public void onCharacteristicChanged(BluetoothGatt gatt,
            BluetoothGattCharacteristic channel) {
        if (Build.VERSION.SDK_INT < 33) onCharacteristicChanged(gatt, channel, channel.getValue());
    }

    @Override public void onConnectionStateChange(BluetoothGatt gatt, int status, int state) {
        if (session != null && (status != BluetoothGatt.GATT_SUCCESS
                || state == BluetoothProfile.STATE_DISCONNECTED)) session.onDisconnected(gatt);
    }

    @Override public void onServiceChanged(BluetoothGatt gatt) {
        if (session != null) session.onDisconnected(gatt);
    }

    @Override public void close() {
        if (session != null) session.close();
    }
}
```

### 密钥和会话

- 自备密钥时，传入目标设备的 **16 字节蓝牙密钥**。`BleSession.authenticate` 只接收原始字节，不解析账号密码、十六进制字符串或 Base64 文本。接入方自行提供临时数组，示例会在方法退出时将其清空。请勿传入仍需复用的原始数组。
- 组件在调用中同步生成首包，不保留传入数组。每次握手通过 [SecureRandom](https://developer.android.com/reference/java/security/SecureRandom) 生成新的随机数。会话材料只用于当前连接的校验、保活和 EA51 车况读取，不写入磁盘，也没有导出接口。
- 关闭、失败或断线时清理组件持有的临时数组。加密提供程序可能持有自己的副本，见 [SecretKeySpec](https://developer.android.com/reference/javax/crypto/spec/SecretKeySpec)。清空数组无法保证进程内所有副本均已擦除。请勿记录密钥、鉴权帧或带有用户标识的日志。

### 回调和退出

| `BleSession.Event` | 含义和处理 |
| --- | --- |
| `AUTHENTICATED` | 三轮写入和对应的仪表应答均已通过。继续转发回调以处理保活。EA52 可以调用一次 `projection` 获取写入器 |
| `REJECTED` | 应答顺序、内容或校验不符合当前会话。停止并核对目标设备、通道和授权 |
| `AUTH_TIMEOUT` | 8 秒内握手未完成。检查订阅、系统时间及通知转发。不要根据超时猜测或轮试密钥 |
| `READ_TIMEOUT` | 一组读取请求提交后，4 秒内未收到对应应答。终止会话，避免误用迟到回包 |
| `INVALID_READ` | 车况应答的校验、长度、填充或接收顺序异常。当前会话不可继续读取 |
| `WRITE_TIMEOUT` / `WRITE_FAILED` | 单次写入等待系统回调超过 3.5 秒，或系统写入失败 |
| `PERMISSION` / `CRYPTO_ERROR` | 连接权限不足或本地加密操作失败 |
| `DISCONNECTED` / `CANCELLED` | 连接或服务失效，或应用在鉴权或读取期间主动关闭会话 |

除 `AUTHENTICATED` 外，上表事件都会结束本次会话。鉴权成功后仍可能发生断线或保活失败。每个会话只尝试一次鉴权，失败后由应用释放连接。组件只对系统未接受的繁忙写入做有限重试，不自动重连或重新发起握手。设备未回复时，单纯等待通知无法完成鉴权。

在 EA52 上，调用 `projection` 时传入实际协商的 MTU 和图片结果回调，按下节流程启停。**所有系统回调只转发给会话一次。** EA51 支持鉴权、保活和固定字段的[只读车况](#原车蓝牙只读车况)。鉴权成功后不会自动校时、轮询车况、开启投屏或触发控车。

结束时先正常停止投屏，再调用 `close()`。关闭会话也会关闭它的写入器，关闭关联写入器也会结束该会话。组件不会替接入方断开或释放 `BluetoothGatt`，请由应用完成清理。

## 车主登录与取钥

可选的 [NiuAccount](src/main/java/ridekit/android/NiuAccount.java) 适配中国大陆账号服务。账号和密码由接入方提供。启用前请向用户说明将向小牛服务提交哪些数据，见[凭据保护说明](../DISCLAIMER.md)。在应用清单的 `<manifest>` 下增加 `<uses-permission android:name="android.permission.INTERNET" />`。仅使用表单或自备密钥时不需要这项权限。

下例沿用上文的 `InstrumentConnection`。在主线程打开表单、展示车辆、处理选中项和关闭会话。网络请求在后台串行执行。用 `showChoices` 展示每个 `Vehicle.label()`，选择时保留原对象。列表为空时提示用户核对车主绑定关系。不要按名称匹配或默认选择第一辆车。

```java
import android.app.Activity;
import java.util.List;
import java.util.function.Consumer;
import ridekit.LoginSession;
import ridekit.android.BleSession;
import ridekit.android.CloudTelemetry;
import ridekit.android.LoginDialog;
import ridekit.android.NiuAccount;

final class OwnerExample implements AutoCloseable {
    private final LoginSession state = new LoginSession();
    private LoginDialog dialog;
    private NiuAccount account;

    void signIn(Activity screen, Consumer<List<NiuAccount.Vehicle>> showChoices,
                Consumer<NiuAccount.Result> failure) {
        if (dialog != null || account != null) return;
        dialog = LoginDialog.show(screen, state, (name, input, done) -> {
            account = new NiuAccount();
            account.login(name, input, event -> {
                boolean ok = event == NiuAccount.Result.SIGNED_IN;
                if (!ok) releaseAccount();
                done.accept(ok);
                if (!ok) failure.accept(event);
            });
        }, () -> {
            dialog = null;
            if (state.state() == LoginSession.State.SIGNED_IN) showChoices.accept(account.vehicles());
            else releaseAccount();
        });
    }

    void refresh(NiuAccount.Vehicle vehicle, Consumer<CloudTelemetry> received,
                 Consumer<NiuAccount.Result> failure) {
        if (state.state() != LoginSession.State.SIGNED_IN) throw new IllegalStateException("Sign in first");
        account.readCloudTelemetry(vehicle, received, event -> {
            if (event == NiuAccount.Result.EXPIRED || event == NiuAccount.Result.NOT_OWNER) close();
            failure.accept(event);
        });
    }

    void selected(NiuAccount.Vehicle vehicle, BleSession link, Consumer<NiuAccount.Result> result) {
        if (state.state() != LoginSession.State.SIGNED_IN) throw new IllegalStateException("Sign in first");
        account.authenticate(vehicle, link, event -> {
            if (event == NiuAccount.Result.EXPIRED || event == NiuAccount.Result.NOT_OWNER) close();
            result.accept(event);
        });
    }

    private void releaseAccount() {
        if (account != null) account.close();
        account = null;
    }

    @Override public void close() {
        state.logout();
        if (dialog != null) dialog.close();
        releaseAccount();
    }
}
```

1. `login` 在返回前清空临时密码数组。登录成功后只保留本次会话需要的令牌和车主车辆列表。当前账号的 `isMaster` 必须是布尔值 `true`。重复、共享、缺失车主标记的记录均不可选。
2. 仅读取[云端车况](#云端只读车况)时，选车后直接调用 `refresh`，跳过蓝牙步骤。需要蓝牙鉴权时，用户确认车辆和设备、应用完成通知订阅后，用 `connection.open(gatt, profile, events)` 创建 `link`，再调用 `selected(vehicle, link, result)`。此路径不要再调用 `link.authenticate(key)`。账号和连接须使用同一个 `Looper`。请求进行中请禁用重复操作。
3. 组件再次核对车主列表，只为选定的车辆取钥。服务返回的蓝牙地址须与连接匹配，响应中如有序列号也须一致。临时密钥直接用于握手，用后清空字节数组。公开接口不返回原始令牌或密钥。组件与接入应用在同一进程中运行，请勿在网络拦截器中记录请求或响应。
4. `AUTH_STARTED` 仅表示已发起握手，投屏仍须等待 `events` 收到 `AUTHENTICATED`。取消、退出或换号时调用示例的 `close()`，并关闭 `InstrumentConnection` 和应用持有的 GATT 连接。已发出的请求可能继续完成，组件会丢弃迟到的结果。

| 结果 | 应用处理 |
| --- | --- |
| `LOGIN_REJECTED`、`VERIFICATION_REQUIRED`、`RATE_LIMITED` | 停止提交，提示用户核对账号、在原厂应用完成验证或稍后再试。组件不会自动重试 |
| `EXPIRED`、`NOT_OWNER` | 清除旧选择，重新登录并核对绑定。不要复用其他会话返回的车辆 |
| `DEVICE_MISMATCH`、`BLE_UNAVAILABLE` | 关闭连接，重新核对设备、订阅状态和蓝牙权限 |
| `INVALID_RESPONSE`、`UNAVAILABLE` | 检查网络及服务兼容性。请勿收集请求、响应、密码摘要或包含车辆标识的 URL |

## 云端只读车况

在 `OwnerExample.signIn` 成功回调中展示 `showChoices` 收到的列表，保留用户选中的 `Vehicle` 原对象。调用上例新增的 `refresh` 即可查询。仅需 `INTERNET` 权限，车况查询不会触发蓝牙连接或获取蓝牙密钥。

```java
import java.util.function.Consumer;
import ridekit.android.CloudTelemetry;
import ridekit.android.NiuAccount;

final class CloudDashboard {
    static void refresh(OwnerExample owner, NiuAccount.Vehicle selected,
                        Consumer<String> show, Consumer<NiuAccount.Result> failure) {
        owner.refresh(selected, data -> show.accept(
                "电量 " + text(data.batteryPercent, "%")
                + "   预计续航 " + text(data.estimatedRangeKm, " km")
                + "\n前轮 " + text(data.frontPressureBar, " bar")
                + "   " + text(data.frontTemperatureC, " °C")
                + "\n后轮 " + text(data.rearPressureBar, " bar")
                + "   " + text(data.rearTemperatureC, " °C")
                + (data.unavailable.isEmpty() ? "" : "\n未取得 " + data.unavailable)), failure);
    }

    private static String text(CloudTelemetry.Reading<?> item, String unit) {
        if (item == null) return "—";
        String time = item.reportedAtMillis == null ? "时间未知"
                : java.text.DateFormat.getDateTimeInstance().format(new java.util.Date(item.reportedAtMillis));
        return item.value + unit + (item.referenceOnly ? "（参考）" : "") + " " + time;
    }
}
```

**权限与时序**　`readCloudTelemetry` 只接受本次登录返回的车主车辆。一次完整刷新先查询绑定列表，再依次请求整车、电池和轮胎报告，返回结果前再次核对绑定。全部使用当前账号的会话。共享车、归属不明、重复记录、其他会话的选车以及已解绑车辆均不可用。响应带有序列号时必须与选车一致。

- 在创建 `NiuAccount` 的线程上调用，回调也在此线程执行。网络请求在后台运行。请在回调前禁用刷新和取钥按钮。重复提交会抛出 `IllegalStateException`。取消、退出或换号时调用 `close()`，旧请求的回调会被丢弃。
- `Reading.value` 是读数，`source` 是 `VEHICLE`（整车）、`BATTERY`（电池）或 `TIRES`（传感器）。`reportedAtMillis` 是来源的毫秒时间戳，缺失或无效时为空。`referenceOnly` 标识连接异常或未确认的参考读数，不能据此判断新鲜度。
- A 仓电量优先使用电池报告。充电时，整车报告在 30 分钟内且不早于有效的电池充电状态报告时，可优先采用该整车电量。续航优先取整车估算。压力从整车补充时使用整车时间，温度始终使用该轮传感器时间。明确未配对的车轮不返回读数。
- 单项服务超时、返回 HTTP 404、5xx 或明确的空数据时，`unavailable` 列出相应来源。有其他可用读数时只回调一次 `received`。成功响应中缺失的字段为 `null`，不会补零或复用上次读数。
- 没有可用数据时回调 `NO_DATA`，若有服务不可用则回调 `UNAVAILABLE`。遇到车辆不匹配、授权失败、限流、验证要求或无效响应时，整轮失败，已收到的部分数据也不会交付。切车或失败后请清空页面上的旧读数。

## 原车蓝牙只读车况

[`BleSession.readTelemetry`](src/main/java/ridekit/android/BleSession.java) 复用已鉴权的连接。自备密钥和车主登录两条接入路径都能使用。收到 `AUTHENTICATED` 后，在会话所属的 `Looper` 上发起一次读取，继续转交系统的写入完成和通知回调。以下示例使用上文的 `InstrumentConnection`。

```java
import java.util.function.Consumer;

final class DisplayTelemetry {
    static boolean read(InstrumentConnection connection, Consumer<String> display) {
        return connection.readOnce(t -> display.accept(
                "档位码 " + raw(t.gearRaw) + "   车速原值 " + raw(t.speedRaw)
                + "\n仪表 " + percent(t.dashboardPercent()) + "   原车 BMS " + percent(t.bmsPercent())
                + "\n前轮胎压 / 胎温原值 " + raw(t.frontPressureRaw) + " / " + raw(t.frontTemperatureRaw)
                + "\n后轮胎压 / 胎温原值 " + raw(t.rearPressureRaw) + " / " + raw(t.rearTemperatureRaw)));
    }

    private static String raw(Integer value) { return value == null ? "—" : value.toString(); }
    private static String percent(Integer value) { return value == null ? "—" : value + "%"; }
}
```

- **发起读取**　每次调用只读一轮。返回 `true` 表示请求已排队。读取中或投屏写入器尚未停止时返回 `false`，不触发回调。尚未鉴权、会话已结束或线程不符时抛出 `IllegalStateException`。
- **接收结果**　全部分组结束后，回调一次 [BleTelemetry](src/main/java/ridekit/android/BleTelemetry.java)。仪表、轮胎和原车 BMS 的数据先后取得。原始字段为 `null` 表示该项被明确拒读。电量百分比方法还会过滤超出 0 到 100 的值，原值仍可查 `dashboardSocRaw` 和 `bmsSocRaw`。请勿把缺失值补成零。
- **拒读与异常**　设备明确拒绝一组查询时才会拆分到更小的组。应答只有按顺序排列的数值，没有字段地址和请求编号。连接上始终只允许一个待答查询，禁止应用另行发送查询。回包校验失败、超时、断线或关闭时，通过会话事件通知应用，本轮不返回残缺结果。关闭并释放原连接，再次读取前重新连接和鉴权。
- **投屏与退出**　EA52 请在创建投屏写入器前读取，或在 `stopProjection()` 回调 `PROJECTION_STOPPED` 后读取。读取期间不能新建写入器或重新启动投屏。使用宿主管理的投屏模式时，请在创建写入器前读完。撤销本轮读取可调用 `session.close()`，这也会结束当前会话。

字段地址、类型与宽度参考 [niu-kqi 的通用字段表](https://github.com/BaesTheorem/niu-kqi/blob/2c6e9b12b1f66279c1932ee67c349ec331ae9928/data/fields.json)。每组最多 4 个字段。EA52 使用明文读取帧，EA51 使用当前会话的单块加密帧，均能在默认 ATT MTU 23 下容纳一组查询和应答。组件不接受调用方提供的寄存器地址或载荷。详见[读数说明](../README.md#原车蓝牙只读车况)。

## 蓝牙投屏启停与图片写入

在 EA52 连接上使用 [BleJpegWriter](src/main/java/ridekit/android/BleJpegWriter.java)。选择 `BleSession` 鉴权时，通过会话创建写入器。若应用自行完成鉴权和保活，仍可沿用直接构造方式，将回调转交独立写入器。`BleNotifications` 保持只读，不向外提供它持有的连接。

调用 `startProjection()` 后等 `PROJECTION_READY`。`send(bitmap)` 接受一张 345 × 255 的位图，内部调用 [InstrumentJpeg](src/main/java/ridekit/android/InstrumentJpeg.java) 和 [BleJpegTransfer](../src/main/java/ridekit/BleJpegTransfer.java)。同一时间只发一张，忙时丢弃新图。

退出时先停止供图，调用 `stopProjection()`，等 `PROJECTION_STOPPED` 后再关闭写入器和释放连接。直接 `close()` 不会发送退出报文。已由应用管理启停时仍可只使用 `send`。完整回调示例和失败处理见[投屏接入指南](../PROJECTION.md)。

## 数据限制与验证

`NiuStatus` 只支持已知轮询的 25 字节明文回包。原请求的字段顺序须为 `40004D → 400109 → 410008 → 100000 → 100006 → 100007 → 10000C`，对应载荷长度依次为 4、4、4、2、1、1、2 字节，共 18 字节。它检查帧头、长度、响应类型、校验和及帧尾。`ignitionOn` 表示电门状态，无法识别时为 `null`。`alarmSoundOn` 表示报警声音开关，不能据此判断车辆是否正在报警。`dashboardSocRaw` 取自载荷偏移 14 的仪表电量，`dashboardPercent()` 只返回 0 到 100 的百分比。回包没有完整的字段标识，不能靠长度判断内容。请勿把任意通知或混合数据流直接当成这种状态帧。

`BleNotifications` 不会主动轮询或执行鉴权。对于只在认证或请求后返回数据的外设，建立蓝牙连接后仍可能没有读数。

只读车况测试使用合成数据，覆盖两种通道、零值、负胎温、胎压字节序、电量越界和单项拒读。另用两台 Android 16 模拟器验证鉴权后读取、保活、回包先于写入回调、重复应答、读取超时、断线、取消和投屏互斥。尚未用实车验证读数单位和车型兼容性。

`sh check.sh --android` 使用合成数据检查车主筛选、重复记录和归属变化，并验证鉴权、保活、应答顺序、校验和随机数匹配。另在两台 Android 16 模拟器间验证 EA52 鉴权后投屏、EA51 鉴权和保活，以及错误密钥、取消、断线和超时处理。未使用真实车辆、账号或密钥。

`sh check.sh --android` 还会编译 [CloudTelemetryTest](src/androidTest/java/ridekit/android/CloudTelemetryTest.java)。该测试依赖 Android 系统的 JSON 实现，需在 Android 上运行。本项目已在模拟器上运行解析测试，并用模拟服务验证了账号隔离、解绑、序列号冲突、凭据失效、部分数据缺失和取消请求。

在未声明联网权限的测试应用内用模拟服务验证了登录、选车、归属复核、取钥和蓝牙握手，也检查了令牌过期、换号、解绑、设备不匹配、取消及异常响应。

在 Android 16 模拟器上检查了登录表单的空输入、提交、失败重试、取消和迟到回调。两台模拟器间验证了扫描、订阅、两段通知合并、断线重连、取消重连、缺少权限和特征不匹配。模拟外设关闭再重开蓝牙时曾出现重连超时，建议重新扫描并由用户选择设备。以上检查使用合成数据，未验证具体车辆或厂商服务。
