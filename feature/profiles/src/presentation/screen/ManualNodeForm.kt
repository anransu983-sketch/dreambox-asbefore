/*
 * This file is part of FlyCat.
 *
 * FlyCat is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (c)  YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.feature.profiles.presentation.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.theme.AppTheme
import com.suanran.dreambox.presentation.theme.UiDp
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.WindowSpinnerPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 手动添加支持的协议。 */
enum class ManualNodeProtocol(val titleKey: String) {
    VMESS("VMess"),
    VLESS("VLESS"),
    TROJAN("Trojan"),
    SHADOWSOCKS("Shadowsocks"),
    SOCKS("Socks"),
    HTTP("HTTP"),
    HYSTERIA2("Hysteria2"),
    WIREGUARD("WireGuard"),
    TSUBASA("Tsubasa"),
}

/** 手动节点表单数据（全协议通用字段池）。 */
class ManualNodeFormState {
    var name by mutableStateOf(TextFieldValue(""))
    var server by mutableStateOf(TextFieldValue(""))
    var port by mutableStateOf(TextFieldValue(""))
    var uuid by mutableStateOf(TextFieldValue(""))       // vless/vmess/tuic
    var password by mutableStateOf(TextFieldValue(""))   // trojan/ss/hysteria2/socks/http
    var cipher by mutableStateOf("aes-128-gcm")         // vmess/ss
    var alterId by mutableStateOf(TextFieldValue("0"))  // vmess
    var network by mutableStateOf("tcp")                // vless/vmess/trojan transport
    var tls by mutableStateOf(false)                    // vless/vmess/trojan/http
    var sni by mutableStateOf(TextFieldValue(""))
    var wsPath by mutableStateOf(TextFieldValue("/"))
    var wsHost by mutableStateOf(TextFieldValue(""))
    var grpcServiceName by mutableStateOf(TextFieldValue(""))
    var flow by mutableStateOf(TextFieldValue(""))      // vless xtls flow
    var skipCertVerify by mutableStateOf(false)
    var username by mutableStateOf(TextFieldValue(""))   // socks/http
    var obfs by mutableStateOf("none")                  // hysteria2
    var obfsPassword by mutableStateOf(TextFieldValue(""))
    var privateKey by mutableStateOf(TextFieldValue("")) // wireguard
    var publicKey by mutableStateOf(TextFieldValue(""))  // wireguard peer
    var presharedKey by mutableStateOf(TextFieldValue(""))
    var localIp by mutableStateOf(TextFieldValue(""))   // wireguard e.g. 10.0.0.2/32
    var dns by mutableStateOf(TextFieldValue(""))
    var mtu by mutableStateOf(TextFieldValue("1280"))

    /** 切协议时把 cipher 校正为该协议选项内的合法值，避免显示与保存不一致（PM-7）。 */
    fun normalizeCipher(protocol: ManualNodeProtocol) {
        val options = when (protocol) {
            ManualNodeProtocol.VMESS -> VMESS_CIPHERS
            ManualNodeProtocol.SHADOWSOCKS -> SHADOWSOCKS_CIPHERS
            else -> return
        }
        if (cipher !in options) cipher = options.first()
    }

    /** 重置全部字段（含凭据），添加页关闭/重开时不驻留（PM-13）。 */
    fun reset() {
        name = TextFieldValue("")
        server = TextFieldValue("")
        port = TextFieldValue("")
        uuid = TextFieldValue("")
        password = TextFieldValue("")
        cipher = "aes-128-gcm"
        alterId = TextFieldValue("0")
        network = "tcp"
        tls = false
        sni = TextFieldValue("")
        wsPath = TextFieldValue("/")
        wsHost = TextFieldValue("")
        grpcServiceName = TextFieldValue("")
        flow = TextFieldValue("")
        skipCertVerify = false
        username = TextFieldValue("")
        obfs = "none"
        obfsPassword = TextFieldValue("")
        privateKey = TextFieldValue("")
        publicKey = TextFieldValue("")
        presharedKey = TextFieldValue("")
        localIp = TextFieldValue("")
        dns = TextFieldValue("")
        mtu = TextFieldValue("1280")
    }

    companion object {
        val VMESS_CIPHERS = listOf("auto", "aes-128-gcm", "chacha20-poly1305", "none")
        val SHADOWSOCKS_CIPHERS =
            listOf("aes-128-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305")
    }

    fun validate(protocol: ManualNodeProtocol): String? {
        if (server.text.isBlank()) return FlyTxt.ManualNode.Validation.ServerRequired
        val p = port.text.trim().toIntOrNull()
        if (p == null || p <= 0 || p > 65535) return FlyTxt.ManualNode.Validation.PortInvalid
        when (protocol) {
            ManualNodeProtocol.VMESS -> {
                if (uuid.text.isBlank()) return FlyTxt.ManualNode.Validation.UuidRequired
                if (alterId.text.trim().toIntOrNull() == null) return FlyTxt.ManualNode.Validation.AlterIdInvalid
            }
            ManualNodeProtocol.VLESS -> {
                if (uuid.text.isBlank()) return FlyTxt.ManualNode.Validation.UuidRequired
            }
            ManualNodeProtocol.TROJAN, ManualNodeProtocol.HYSTERIA2, ManualNodeProtocol.TSUBASA -> {
                if (password.text.isBlank()) return FlyTxt.ManualNode.Validation.PasswordRequired
                if (protocol == ManualNodeProtocol.TSUBASA && mtu.text.isNotBlank()) {
                    val mtuValue = mtu.text.trim().toIntOrNull()
                    if (mtuValue == null || mtuValue !in 1200..65507) return FlyTxt.ManualNode.Validation.MtuInvalid
                }
            }
            ManualNodeProtocol.SHADOWSOCKS -> {
                if (password.text.isBlank()) return FlyTxt.ManualNode.Validation.PasswordRequired
            }
            ManualNodeProtocol.WIREGUARD -> {
                if (privateKey.text.isBlank()) return FlyTxt.ManualNode.Validation.PrivateKeyRequired
                if (publicKey.text.isBlank()) return FlyTxt.ManualNode.Validation.PublicKeyRequired
                val mtuValue = mtu.text.trim().toIntOrNull()
                if (mtuValue == null || mtuValue <= 0) return FlyTxt.ManualNode.Validation.MtuInvalid
            }
            else -> {}
        }
        return null
    }

    /** 生成 Mihomo/Clash 格式的 proxy Map。所有文本字段 trim 后写入（PM-23）。 */
    fun buildProxyMap(protocol: ManualNodeProtocol): Map<String, Any?> {
        // 保存前再校正一次 cipher，保证与界面显示一致（PM-7）。
        normalizeCipher(protocol)
        val serverValue = server.text.trim()
        val portValue = port.text.trim()
        val nodeName = name.text.trim().ifBlank { "$serverValue:$portValue" }
        val portInt = portValue.toIntOrNull() ?: 0
        val passwordValue = password.text.trim()
        val sniValue = sni.text.trim()
        return when (protocol) {
            ManualNodeProtocol.VMESS -> {
                val m = linkedMapOf<String, Any?>(
                    "name" to nodeName, "type" to "vmess",
                    "server" to serverValue, "port" to portInt,
                    "uuid" to uuid.text.trim(),
                    "alterId" to (alterId.text.trim().toIntOrNull() ?: 0),
                    "cipher" to cipher,
                )
                m.applyManualTransport()
                m
            }
            ManualNodeProtocol.VLESS -> {
                val m = linkedMapOf<String, Any?>(
                    "name" to nodeName, "type" to "vless",
                    "server" to serverValue, "port" to portInt,
                    "uuid" to uuid.text.trim(), "encryption" to "none",
                )
                if (flow.text.isNotBlank()) m["flow"] = flow.text.trim()
                m.applyManualTransport()
                m
            }
            ManualNodeProtocol.TROJAN -> {
                val m = linkedMapOf<String, Any?>(
                    "name" to nodeName, "type" to "trojan",
                    "server" to serverValue, "port" to portInt,
                    "password" to passwordValue,
                )
                if (sniValue.isNotEmpty()) m["sni"] = sniValue
                if (skipCertVerify) m["skip-cert-verify"] = true
                m.applyManualTransport()
                m
            }
            ManualNodeProtocol.SHADOWSOCKS -> linkedMapOf(
                "name" to nodeName, "type" to "ss",
                "server" to serverValue, "port" to portInt,
                "cipher" to cipher, "password" to passwordValue,
            )
            ManualNodeProtocol.SOCKS -> {
                val m = linkedMapOf<String, Any?>(
                    "name" to nodeName, "type" to "socks5",
                    "server" to serverValue, "port" to portInt,
                )
                if (username.text.isNotBlank()) {
                    m["username"] = username.text.trim()
                    m["password"] = passwordValue
                }
                if (tls) {
                    m["tls"] = true
                    if (sniValue.isNotEmpty()) m["sni"] = sniValue
                }
                if (skipCertVerify) m["skip-cert-verify"] = true
                m
            }
            ManualNodeProtocol.HTTP -> {
                val m = linkedMapOf<String, Any?>(
                    "name" to nodeName, "type" to "http",
                    "server" to serverValue, "port" to portInt,
                )
                if (username.text.isNotBlank()) {
                    m["username"] = username.text.trim()
                    m["password"] = passwordValue
                }
                if (tls) {
                    m["tls"] = true
                    if (sniValue.isNotEmpty()) m["sni"] = sniValue
                }
                if (skipCertVerify) m["skip-cert-verify"] = true
                m
            }
            ManualNodeProtocol.HYSTERIA2 -> {
                val m = linkedMapOf<String, Any?>(
                    "name" to nodeName, "type" to "hysteria2",
                    "server" to serverValue, "port" to portInt,
                    "password" to passwordValue,
                )
                if (sniValue.isNotEmpty()) m["sni"] = sniValue
                if (skipCertVerify) m["skip-cert-verify"] = true
                if (obfs != "none") {
                    m["obfs"] = obfs
                    if (obfsPassword.text.isNotBlank()) m["obfs-password"] = obfsPassword.text.trim()
                }
                m
            }
            ManualNodeProtocol.WIREGUARD -> {
                val m = linkedMapOf<String, Any?>(
                    "name" to nodeName, "type" to "wireguard",
                    "server" to serverValue, "port" to portInt,
                    "ip" to localIp.text.trim().ifBlank { "10.0.0.2/32" },
                    "private-key" to privateKey.text.trim(),
                    "public-key" to publicKey.text.trim(),
                )
                if (presharedKey.text.isNotBlank()) m["preshared-key"] = presharedKey.text.trim()
                if (dns.text.isNotBlank()) m["dns"] = dns.text.split(",").map { it.trim() }.filter { it.isNotBlank() }
                m["mtu"] = mtu.text.trim().toIntOrNull() ?: 1280
                m
            }
            ManualNodeProtocol.TSUBASA -> {
                val m = linkedMapOf<String, Any?>(
                    "name" to nodeName, "type" to "tsubasa",
                    "server" to serverValue, "port" to portInt,
                    "password" to passwordValue,
                    "udp" to true,
                    "paths" to 4,
                    "fec" to true,
                    "mtu" to (mtu.text.trim().toIntOrNull()?.takeIf { it in 1200..65507 } ?: 1452),
                )
                if (obfs == "tls") {
                    m["obfs"] = true
                    m["obfs-prefix"] = "tls"
                } else {
                    m["obfs"] = false
                    m["obfs-prefix"] = "none"
                }
                m
            }
        }
    }

    private fun MutableMap<String, Any?>.applyManualTransport() {
        if (tls) {
            this["tls"] = true
            if (sni.text.isNotBlank()) this["servername"] = sni.text.trim()
            if (skipCertVerify) this["skip-cert-verify"] = true
        }
        when (network) {
            "ws" -> {
                this["network"] = "ws"
                val wsOpts = linkedMapOf<String, Any?>("path" to wsPath.text.trim().ifBlank { "/" })
                if (wsHost.text.isNotBlank()) wsOpts["headers"] = mapOf("Host" to wsHost.text.trim())
                this["ws-opts"] = wsOpts
            }
            "grpc" -> {
                this["network"] = "grpc"
                this["grpc-opts"] = linkedMapOf("grpc-service-name" to grpcServiceName.text.trim())
            }
        }
    }
}

@Composable
internal fun ManualNodeContent(
    protocol: ManualNodeProtocol,
    form: ManualNodeFormState,
    error: String,
    onProtocolChange: (ManualNodeProtocol) -> Unit,
    onSave: () -> Unit,
) {
    val spacing = AppTheme.spacing
    // 保存按钮固定在滚动区外，避免长表单滚到底才保存、与 sheet 手势竞争（PM-26）。
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(UiDp.dp16),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(UiDp.dp16),
        ) {
            Card {
                WindowSpinnerPreference(
                    title = FlyTxt.ManualNode.Protocol,
                    items = ManualNodeProtocol.entries.map { DropdownItem(it.titleKey) },
                    selectedIndex = protocol.ordinal,
                    onSelectedIndexChange = { onProtocolChange(ManualNodeProtocol.entries[it]) },
                )
            }

            Card {
                Column(
                    modifier = Modifier.padding(horizontal = UiDp.dp16, vertical = UiDp.dp8),
                    verticalArrangement = Arrangement.spacedBy(UiDp.dp4),
                ) {
                    NodeTextField(
                        value = form.name, onValueChange = { form.name = it },
                        label = FlyTxt.ManualNode.Name,
                    )
                    NodeTextField(
                        value = form.server, onValueChange = { form.server = it },
                        label = FlyTxt.ManualNode.Server,
                    )
                    NodeTextField(
                        value = form.port,
                        onValueChange = { form.port = digitTextFieldValue(it, maxLength = 5) },
                        label = FlyTxt.ManualNode.Port,
                        keyboardType = KeyboardType.Number,
                    )

                    when (protocol) {
                        ManualNodeProtocol.VMESS -> {
                            NodeTextField(value = form.uuid, onValueChange = { form.uuid = it }, label = FlyTxt.ManualNode.Uuid)
                            NodeTextField(
                                value = form.alterId,
                                onValueChange = { form.alterId = digitTextFieldValue(it, maxLength = 6) },
                                label = FlyTxt.ManualNode.AlterId,
                                keyboardType = KeyboardType.Number,
                            )
                            CipherSelector(selected = form.cipher, onSelect = { form.cipher = it }, options = ManualNodeFormState.VMESS_CIPHERS)
                            TransportSelector(form)
                            TlsSwitch(form)
                        }
                        ManualNodeProtocol.VLESS -> {
                            NodeTextField(value = form.uuid, onValueChange = { form.uuid = it }, label = FlyTxt.ManualNode.Uuid)
                            NodeTextField(value = form.flow, onValueChange = { form.flow = it }, label = FlyTxt.ManualNode.Flow)
                            TransportSelector(form)
                            TlsSwitch(form)
                        }
                        ManualNodeProtocol.TROJAN -> {
                            NodeTextField(value = form.password, onValueChange = { form.password = it }, label = FlyTxt.ManualNode.Password, isPassword = true)
                            NodeTextField(value = form.sni, onValueChange = { form.sni = it }, label = FlyTxt.ManualNode.Sni)
                            SkipCertVerifySwitch(form)
                            TransportSelector(form)
                        }
                        ManualNodeProtocol.SHADOWSOCKS -> {
                            CipherSelector(selected = form.cipher, onSelect = { form.cipher = it }, options = ManualNodeFormState.SHADOWSOCKS_CIPHERS)
                            NodeTextField(value = form.password, onValueChange = { form.password = it }, label = FlyTxt.ManualNode.Password, isPassword = true)
                        }
                        ManualNodeProtocol.SOCKS, ManualNodeProtocol.HTTP -> {
                            NodeTextField(value = form.username, onValueChange = { form.username = it }, label = FlyTxt.ManualNode.Username)
                            NodeTextField(value = form.password, onValueChange = { form.password = it }, label = FlyTxt.ManualNode.Password, isPassword = true)
                            TlsSwitch(form)
                        }
                        ManualNodeProtocol.HYSTERIA2 -> {
                            NodeTextField(value = form.password, onValueChange = { form.password = it }, label = FlyTxt.ManualNode.Password, isPassword = true)
                            NodeTextField(value = form.sni, onValueChange = { form.sni = it }, label = FlyTxt.ManualNode.Sni)
                            ObfsSelector(form)
                            SkipCertVerifySwitch(form)
                        }
                        ManualNodeProtocol.WIREGUARD -> {
                            NodeTextField(value = form.privateKey, onValueChange = { form.privateKey = it }, label = FlyTxt.ManualNode.PrivateKey, isPassword = true)
                            NodeTextField(value = form.publicKey, onValueChange = { form.publicKey = it }, label = FlyTxt.ManualNode.PublicKey)
                            NodeTextField(value = form.presharedKey, onValueChange = { form.presharedKey = it }, label = FlyTxt.ManualNode.PresharedKey, isPassword = true)
                            NodeTextField(value = form.localIp, onValueChange = { form.localIp = it }, label = FlyTxt.ManualNode.LocalIp)
                            NodeTextField(value = form.dns, onValueChange = { form.dns = it }, label = FlyTxt.ManualNode.Dns)
                            NodeTextField(
                                value = form.mtu,
                                onValueChange = { form.mtu = digitTextFieldValue(it, maxLength = 5) },
                                label = FlyTxt.ManualNode.Mtu,
                                keyboardType = KeyboardType.Number,
                            )
                        }
                        ManualNodeProtocol.TSUBASA -> {
                            NodeTextField(value = form.password, onValueChange = { form.password = it }, label = FlyTxt.ManualNode.Password, isPassword = true)
                            TsubasaObfsSelector(form)
                            NodeTextField(
                                value = form.mtu,
                                onValueChange = { form.mtu = digitTextFieldValue(it, maxLength = 5) },
                                label = FlyTxt.ManualNode.Mtu,
                                keyboardType = KeyboardType.Number,
                            )
                        }
                    }
                }
            }
        }

        if (error.isNotEmpty()) {
            Text(
                text = error,
                color = MiuixTheme.colorScheme.error,
                style = MiuixTheme.textStyles.body2,
            )
        }

        TextButton(
            text = FlyTxt.ManualNode.Save,
            onClick = onSave,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 只保留数字并按光标前数字个数恢复光标位置，不强制甩到末尾（PM-23）。 */
internal fun digitTextFieldValue(input: TextFieldValue, maxLength: Int): TextFieldValue {
    val digitsBeforeCursor = input.text.take(input.selection.start).count(Char::isDigit)
    val filtered = input.text.filter(Char::isDigit).take(maxLength)
    val cursor = digitsBeforeCursor.coerceAtMost(filtered.length)
    return TextFieldValue(filtered, TextRange(cursor))
}

@Composable
private fun NodeTextField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    label: String,
    isPassword: Boolean = false,
    keyboardType: KeyboardType? = null,
) {
    TextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        useLabelAsPlaceholder = true,
        singleLine = true,
        visualTransformation = if (isPassword) {
            PasswordVisualTransformation()
        } else {
            VisualTransformation.None
        },
        keyboardOptions = KeyboardOptions(
            keyboardType = keyboardType ?: if (isPassword) KeyboardType.Password else KeyboardType.Text,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun CipherSelector(selected: String, onSelect: (String) -> Unit, options: List<String>) {
    WindowSpinnerPreference(
        title = FlyTxt.ManualNode.Cipher,
        items = options.map { DropdownItem(it) },
        selectedIndex = options.indexOf(selected).coerceAtLeast(0),
        onSelectedIndexChange = { onSelect(options[it]) },
    )
}

@Composable
private fun TransportSelector(form: ManualNodeFormState) {
    val options = listOf("tcp", "ws", "grpc")
    WindowSpinnerPreference(
        title = FlyTxt.ManualNode.Transport,
        items = options.map { DropdownItem(it) },
        selectedIndex = options.indexOf(form.network).coerceAtLeast(0),
        onSelectedIndexChange = { form.network = options[it] },
    )
    if (form.network == "ws") {
        NodeTextField(value = form.wsPath, onValueChange = { form.wsPath = it }, label = FlyTxt.ManualNode.WsPath)
        NodeTextField(value = form.wsHost, onValueChange = { form.wsHost = it }, label = FlyTxt.ManualNode.WsHost)
    }
    if (form.network == "grpc") {
        NodeTextField(value = form.grpcServiceName, onValueChange = { form.grpcServiceName = it }, label = FlyTxt.ManualNode.GrpcServiceName)
    }
}

@Composable
private fun TlsSwitch(form: ManualNodeFormState) {
    BasicComponent(
        title = FlyTxt.ManualNode.Tls,
        endActions = {
            Switch(checked = form.tls, onCheckedChange = { form.tls = it })
        },
        onClick = { form.tls = !form.tls },
    )
    if (form.tls) {
        NodeTextField(value = form.sni, onValueChange = { form.sni = it }, label = FlyTxt.ManualNode.Sni)
        SkipCertVerifySwitch(form)
    }
}

@Composable
private fun SkipCertVerifySwitch(form: ManualNodeFormState) {
    BasicComponent(
        title = FlyTxt.ManualNode.SkipCertVerify,
        endActions = {
            Switch(checked = form.skipCertVerify, onCheckedChange = { form.skipCertVerify = it })
        },
        onClick = { form.skipCertVerify = !form.skipCertVerify },
    )
}

@Composable
private fun ObfsSelector(form: ManualNodeFormState) {
    val options = listOf("none", "salamander")
    WindowSpinnerPreference(
        title = FlyTxt.ManualNode.Obfs,
        items = options.map { DropdownItem(it) },
        selectedIndex = options.indexOf(form.obfs).coerceAtLeast(0),
        onSelectedIndexChange = { form.obfs = options[it] },
    )
    if (form.obfs != "none") {
        NodeTextField(value = form.obfsPassword, onValueChange = { form.obfsPassword = it }, label = FlyTxt.ManualNode.ObfsPassword, isPassword = true)
    }
}

@Composable
private fun TsubasaObfsSelector(form: ManualNodeFormState) {
    val options = listOf("none", "tls")
    WindowSpinnerPreference(
        title = FlyTxt.ManualNode.Obfs,
        items = options.map { DropdownItem(it) },
        selectedIndex = options.indexOf(form.obfs).coerceAtLeast(0),
        onSelectedIndexChange = { form.obfs = options[it] },
    )
}
