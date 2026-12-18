# 在 Android 接入登录表单、蓝牙通知、鉴权和仪表投屏

[项目首页](../README.md) · [使用边界](../DISCLAIMER.md) · [登录弹窗](src/main/java/ridekit/android/LoginDialog.java) · [蓝牙通知](src/main/java/ridekit/android/BleNotifications.java) · [蓝牙鉴权](#蓝牙鉴权)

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

`LoginDialog` 显示接入应用的名称。它检查空输入，提交期间禁止重复点击，支持失败后重试、取消和关闭。接入方实现 `LoginDialog.Submit` 并回传结果。表单本身没有网络请求。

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
import ridekit.android.BleSession;

final class InstrumentConnection extends BluetoothGattCallback implements AutoCloseable {
    private volatile BleSession session;

    void authenticate(BluetoothGatt gatt, BleSession.Profile profile, byte[] temporaryKey,
                      Consumer<BleSession.Event> events) {
        try {
            if (session != null) throw new IllegalStateException("Use a new connection");
            session = new BleSession(gatt, profile, events);
            session.authenticate(temporaryKey);
        } finally {
            if (temporaryKey != null) Arrays.fill(temporaryKey, (byte) 0);
        }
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

- 传入目标设备的 **16 字节蓝牙密钥**。接口只接收原始字节，不解析账号密码、十六进制字符串或 Base64 文本。接入方自行提供临时数组，示例会在方法退出时将其清空。请勿传入仍需复用的原始数组。
- 组件在调用中同步生成首包，不保留传入数组。每次握手通过 [SecureRandom](https://developer.android.com/reference/java/security/SecureRandom) 生成新的随机数。会话材料只用于当前连接的校验和保活，不写入磁盘，也没有导出接口。
- 关闭、失败或断线时清理组件持有的临时数组。加密提供程序可能持有自己的副本，见 [SecretKeySpec](https://developer.android.com/reference/javax/crypto/spec/SecretKeySpec)。清空数组无法保证进程内所有副本均已擦除。请勿记录密钥、鉴权帧或带有用户标识的日志。

### 回调和退出

| `BleSession.Event` | 含义和处理 |
| --- | --- |
| `AUTHENTICATED` | 三轮写入和对应的仪表应答均已通过。继续转发回调以处理保活。EA52 可以调用一次 `projection` 获取写入器 |
| `REJECTED` | 应答顺序、内容或校验不符合当前会话。停止并核对目标设备、通道和授权 |
| `AUTH_TIMEOUT` | 8 秒内握手未完成。检查订阅、系统时间及通知转发。不要根据超时猜测或轮试密钥 |
| `WRITE_TIMEOUT` / `WRITE_FAILED` | 单次写入等待系统回调超过 3.5 秒，或系统写入失败 |
| `PERMISSION` / `CRYPTO_ERROR` | 连接权限不足或本地加密操作失败 |
| `DISCONNECTED` / `CANCELLED` | 连接或服务失效，或应用在鉴权中主动关闭会话 |

除 `AUTHENTICATED` 外，上表事件都会结束本次会话。鉴权成功后仍可能发生断线或保活失败。每个会话只尝试一次鉴权，失败后由应用释放连接。组件只对系统未接受的繁忙写入做有限重试，不自动重连或重新发起握手。设备未回复时，单纯等待通知无法完成鉴权。

在 EA52 上，调用 `projection` 时传入实际协商的 MTU 和图片结果回调，按下节流程启停。**所有系统回调只转发给会话一次。** EA51 支持鉴权和保活，不开放加密业务读写。鉴权成功后不会自动校时、轮询车况、开启投屏或触发控车。

结束时先正常停止投屏，再调用 `close()`。关闭会话也会关闭它的写入器，关闭关联写入器也会结束该会话。组件不会替接入方断开或释放 `BluetoothGatt`，请由应用完成清理。

## 蓝牙投屏启停与图片写入

在 EA52 连接上使用 [BleJpegWriter](src/main/java/ridekit/android/BleJpegWriter.java)。选择 `BleSession` 鉴权时，通过会话创建写入器。若应用自行完成鉴权和保活，仍可沿用直接构造方式，将回调转交独立写入器。`BleNotifications` 保持只读，不向外提供它持有的连接。

调用 `startProjection()` 后等 `PROJECTION_READY`。`send(bitmap)` 接受一张 345 × 255 的位图，内部调用 [InstrumentJpeg](src/main/java/ridekit/android/InstrumentJpeg.java) 和 [BleJpegTransfer](../src/main/java/ridekit/BleJpegTransfer.java)。同一时间只发一张，忙时丢弃新图。

退出时先停止供图，调用 `stopProjection()`，等 `PROJECTION_STOPPED` 后再关闭写入器和释放连接。直接 `close()` 不会发送退出报文。已由应用管理启停时仍可只使用 `send`。完整回调示例和失败处理见[投屏接入指南](../PROJECTION.md)。

## 数据限制与验证

`NiuStatus` 只支持特定轮询顺序对应的 25 字节明文回包，载荷为 18 字节。它检查帧头、长度、响应类型、校验和及帧尾。`ignitionOn` 表示电门状态，无法识别时为 `null`。`alarmSoundOn` 表示报警声音开关，不能据此判断车辆是否正在报警。回包没有完整的字段标识，不能靠长度判断内容。请勿把任意通知或混合数据流直接当成这种状态帧。

`BleNotifications` 不会主动轮询或执行鉴权。对于只在认证或请求后返回数据的外设，建立蓝牙连接后仍可能没有读数。

`sh check.sh --android` 使用临时生成的测试数据验证鉴权、保活、应答顺序、校验和随机数匹配。另在两台 Android 16 模拟器间验证 EA52 鉴权后投屏、EA51 鉴权和保活，以及错误密钥、取消、断线和超时处理。未使用真实车辆、账号或密钥。

本次在 Android 16 模拟器上检查了登录表单的空输入、提交、失败重试、取消和迟到回调。两台模拟器间验证了扫描、订阅、两段通知合并、断线重连、取消重连、缺少权限和特征不匹配。模拟外设关闭再重开蓝牙时曾出现重连超时，建议重新扫描并由用户选择设备。以上检查使用合成数据，未验证具体车辆或厂商服务。
