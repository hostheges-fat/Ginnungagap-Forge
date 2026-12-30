package anyfree.tools.wlan

import android.content.Context
import android.content.Intent
import android.security.KeyChain
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import anyfree.tools.core.FilterEngine
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.ContentSigner
import org.bouncycastle.operator.DefaultSignatureAlgorithmIdentifierFinder
import org.bouncycastle.operator.OperatorCreationException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.math.BigInteger
import java.net.IDN
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.KeyPair
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.X509KeyManager
import javax.security.auth.x500.X500Principal

/**
 * HTTPS 过滤骨架：本地 CA 生成/引导安装 + 按域名签叶子证书。
 * 现实边界（如实标注）：安卓 7+ App 默认不信任用户 CA，淘宝/支付宝/微信等
 * 还做证书固定——解密对它们无效，硬解断网。有效范围：浏览器、信任用户 CA
 * 且未固定的 App。淘宝支付宝的广告主要靠 DNS 域名拦截那层。
 * CA 私钥在 AndroidKeyStore 内生成、不可导出，签名走 Signature API；
 * 应用私有目录只存 CA 证书（公开材料），不进代码/日志/Git。
 */

/**
 * 叶子证书缓存:有界 LRU。原先 ConcurrentHashMap 无上限,代理开着浏览一天
 * 几千个域名每个都留一份 RSA 私钥+SSLContext 在内存里,后台保活更容易被
 * 系统清掉。淘汰只影响下次要重签,正在用的连接握着自己的引用不受影响。
 * 纯逻辑可单测;调用方负责并发(内部同步)。
 */
internal class BoundedLeafCache<V>(private val maxEntries: Int = 128) {
    // accessOrder=true:get 也算用过,淘汰先淘汰最久没用的
    private val entries = LinkedHashMap<String, V>(64, 0.75f, true)

    @Synchronized fun get(host: String): V? = entries[host]

    @Synchronized fun put(host: String, value: V) {
        entries[host] = value
        val iterator = entries.entries.iterator()
        while (entries.size > maxEntries && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
        }
    }

    @Synchronized fun clear() = entries.clear()

    @Synchronized fun size(): Int = entries.size
}

/**
 * 分片锁：同键同锁（同域名并发首连只签一次），不同域名大多落
 * 不同片可并行签。原先一把全局锁，RSA 密钥生成不便宜，浏览器
 * 一页几十个新域名首连全排在一把锁后串行签，队尾的 CONNECT
 * 还没回 200 就先等几秒。片数固定，锁对象不随域名数涨。
 */
internal class StripedLocks(private val stripes: Int = 16) {
    private val locks = Array(stripes) { Any() }

    fun lockFor(key: String): Any =
        locks[(key.hashCode() and Int.MAX_VALUE) % stripes]
}

/**
 * 叶子证书要用的主机名规范化:小写、去尾点、国际域名转 punycode。
 * 认不准的一律返回 null,调用方退回盲隧道不断网——原先怪域名
 * (带逗号/空格/中文原样)直接喂 X500Name("CN=$host") 会抛异常,
 * 异常没人接,整条连接被断,连盲隧道兜底都走不到。
 * IP 字面量原样返回(小写),SAN 类型另由 [leafSanType] 定。
 */
internal fun normalizeLeafHost(host: String): String? {
    val h = host.trim().trimEnd('.').lowercase()
    if (h.isEmpty() || h.length > 253) return null
    if (':' in h) {
        // isIpLiteral 见冒号就认 IPv6,这里再验真伪:垃圾冒号串
        // 喂给 SAN iPAddress 只会签发失败,不如直接退盲隧道
        if ('%' in h || !h.all { it.isDigit() || it in 'a'..'f' || it == ':' || it == '.' }) {
            return null
        }
        val parsed = runCatching { java.net.InetAddress.getByName(h) }.getOrNull()
        return if (parsed is java.net.Inet6Address) h else null
    }
    if (isIpLiteral(h)) return h
    // 先挡住会弄坏 X.500 名字或 SAN 的字符,再转 punycode
    if (h.any { it.isWhitespace() || it.isISOControl() || it in ",=+\"<>#;/\\@[]!*?'" }) {
        return null
    }
    val ascii = runCatching { IDN.toASCII(h) }.getOrNull() ?: return null
    if (ascii.isEmpty() || ascii.length > 253) return null
    // 每段 1..63、不以连字符开头结尾;单标签(内网名)放行
    for (label in ascii.split('.')) {
        if (label.isEmpty() || label.length > 63) return null
        if (label.first() == '-' || label.last() == '-') return null
        if (!label.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
    }
    return ascii
}

/**
 * 叶子 SAN 类型:IP 目标必须用 iPAddress,原先一律 dNSName,
 * 客户端按 IP 校验时对不上、握手必失败。域名用 dNSName。
 * 返回 GeneralName 的 tag 值(7=iPAddress,2=dNSName)。
 */
internal fun leafSanType(normalizedHost: String): Int =
    if (isIpLiteral(normalizedHost)) GeneralName.iPAddress else GeneralName.dNSName

/**
 * HTTPS 层三方合并（纯逻辑可测）：用户规则 > cn 规则（含路径）> 66 万域名表。
 * 用户放行解除两层拦截，但 cn 给的 TUNNEL_ONLY（固定/支付）不解除——
 * 放行不等于允许解密。域名表命中时连固定站的广告子域也断，不解密。
 */
fun combineHttpsDecision(
    user: UserRuleAction?,
    cn: anyfree.tools.core.FilterResult,
    domainBlocked: Boolean
): anyfree.tools.core.FilterResult {
    if (user == UserRuleAction.BLOCK)
        return anyfree.tools.core.FilterResult(
            anyfree.tools.core.Decision.BLOCK, null, "用户拦截")
    if (cn.decision == anyfree.tools.core.Decision.BLOCK)
        return if (user == UserRuleAction.ALLOW)
            anyfree.tools.core.FilterResult(
                anyfree.tools.core.Decision.ALLOW, null, "用户放行")
        else cn
    if (domainBlocked && user != UserRuleAction.ALLOW)
        return anyfree.tools.core.FilterResult(
            anyfree.tools.core.Decision.BLOCK, null, "域名拦截表")
    return cn
}

object HttpsFilter {
    // CA 证书（公开材料）存文件；私钥只在 AndroidKeyStore，别名固定
    private const val CA_CERT_FILE = "anyfree-ca.crt"
    // 旧版写死口令的 PKCS12：私钥无法安全迁入（minSdk 26 无导入 API），直接废弃
    private const val LEGACY_CA_FILE = "anyfree-ca.p12"
    private const val ALIAS = "anyfree-ca"
    @Volatile private var engine: FilterEngine? = null
    private val leafCache = BoundedLeafCache<SSLContext>()
    // 同一域名并发首连只签一次:RSA 生成不便宜,别几个线程各签一份;
    // 不同域名分片并行,不在一把全局锁后排队
    private val leafCreateLocks = StripedLocks()
    // CA 配对缓存:原先每签一张叶子都重走 loadCa(KeyStore 加载+
    // 取私钥+读证书文件+公钥比对+删旧文件),几十个域名首连就是
    // 几十遍。签发失败清缓存,下次重读,不拿坏配对一直失败。
    @Volatile private var cachedCa: Pair<PrivateKey, X509Certificate>? = null

    fun rules(context: Context): FilterEngine = engine ?: synchronized(this) {
        // 读不到不缓存空引擎、不抛异常断代理：这次按无 cn 规则走
        // （AdBlock 健康状态会报规则没加载），下次调用再重试
        engine ?: runCatching {
            FilterEngine(
                context.assets.open("cn-platform-rules.txt").bufferedReader().readLines()
            )
        }.getOrNull()?.also { engine = it } ?: FilterEngine(emptyList())
    }

    /**
     * 用户规则优先：点了拦截的域名连固定站也直接断（DNS 层本来也会拦）；
     * 点了放行只解除规则拦截，固定站仍走盲隧道不解密。
     * cn 路径规则之外再查 66 万域名表（与直连 DNS 同一份、认广告拦截开关）：
     * 原先只查 cn 规则，doubleclick 这类在代理层解密转发、漏拦；
     * DNS 通道开着时它先被拦，所以这层是代理单独用/解析绕过时的补漏。
     */
    fun decide(
        context: Context, host: String, path: String = "/"
    ): anyfree.tools.core.FilterResult {
        val user = UserRules.decision(context, host)
        val cn = rules(context).decide(host, path)
        // 66 万表只在 cn 没拦下时补查：cn 路径拦截已够，省一次查表；
        // AdBlock 内部同样认用户规则和 cn 例外具体程度，不会误杀图源/支付。
        val domainBlocked = cn.decision != anyfree.tools.core.Decision.BLOCK &&
            AdBlock.isBlocked(
                context, host,
                builtinEnabled = EnginePrefs.adBlockEnabled(context)
            )
        return combineHttpsDecision(user, cn, domainBlocked)
    }

    /** 当前 CA 是否可用（KeyStore 私钥与证书文件齐全且配对）。 */
    fun caExists(context: Context): Boolean = loadCa(context) != null

    private fun androidKeyStore(): KeyStore =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /**
     * 生成本地 CA（RSA 2048，10 年）。已存在不覆盖。
     * 密钥对在 AndroidKeyStore 内生成，私钥不可导出；证书以该私钥自签
     * （带 CA 基本约束），DER 存应用私有目录。
     * 旧 PKCS12 CA 不迁移：删旧文件、生成新 CA，用户需重新装证书。
     */
    @Synchronized
    fun ensureCa(context: Context): X509Certificate {
        loadCa(context)?.let {
            cachedCa = it
            return it.second
        }
        // 要重建了:先作废缓存与旧叶子,重建期间的叶子签发宁可
        // 退盲隧道,也别拿马上要删的旧 CA 签
        cachedCa = null
        leafCache.clear()
        val ks = androidKeyStore()
        if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
        val now = System.currentTimeMillis()
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setKeySize(2048)
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
            .setCertificateSubject(X500Principal("CN=AnyFREE WLAN,O=AnyFREE"))
            .setCertificateSerialNumber(BigInteger.valueOf(now))
            .setCertificateNotBefore(Date(now - 86400_000))
            .setCertificateNotAfter(Date(now + 10L * 365 * 86400_000))
            .build()
        val kp = KeyPairGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
            .apply { initialize(spec) }.genKeyPair()
        val cert = authorityCertificate(kp, now)
        check(writeBytesAtomically(File(context.filesDir, CA_CERT_FILE), cert.encoded))
        cachedCa = kp.private to cert
        return cert
    }

    internal fun authorityCertificate(kp: KeyPair, now: Long): X509Certificate {
        val name = X500Name("CN=AnyFREE WLAN,O=AnyFREE")
        val builder = JcaX509v3CertificateBuilder(
            name, BigInteger.valueOf(now), Date(now - 86400_000),
            Date(now + 10L * 365 * 86400_000), name, kp.public
        ).addExtension(Extension.basicConstraints, true, BasicConstraints(true))
            .addExtension(Extension.keyUsage, true,
                KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))
        return JcaX509CertificateConverter().getCertificate(
            builder.build(KeyStoreContentSigner(kp.private))
        )
    }

    /**
     * 取 CA 私钥（KeyStore 内、不可导出）与证书。任一缺失、损坏或
     * 公钥不配对（备份恢复、数据被清一半等）返回 null，ensureCa 会重建。
     * 顺手删旧 PKCS12 文件，旧私钥不留盘。
     */
    private fun loadCa(context: Context): Pair<PrivateKey, X509Certificate>? {
        File(context.filesDir, LEGACY_CA_FILE).delete()
        return runCatching {
            val ks = androidKeyStore()
            val key = ks.getKey(ALIAS, null) as? PrivateKey ?: return null
            val f = File(context.filesDir, CA_CERT_FILE)
            if (!f.exists()) return null
            val cert = f.inputStream().use {
                CertificateFactory.getInstance("X.509").generateCertificate(it)
            } as X509Certificate
            val ksCert = ks.getCertificate(ALIAS) as? X509Certificate ?: return null
            if (!ksCert.publicKey.encoded.contentEquals(cert.publicKey.encoded)) return null
            key to cert
        }.getOrNull()
    }

    /** 系统证书安装引导（用户手动确认，装到用户 CA 区）。 */
    fun installIntent(context: Context): Intent {
        val cert = ensureCa(context)
        return KeyChain.createInstallIntent().apply {
            putExtra(KeyChain.EXTRA_CERTIFICATE, cert.encoded)
            putExtra(KeyChain.EXTRA_NAME, "AnyFREE WLAN")
        }
    }

    /** 用户 CA 区里有没有当前 CA 的证书（按公钥匹配，旧 CA 证书不算）。 */
    fun caInstalled(): Boolean = runCatching {
        val ourKey = (androidKeyStore().getCertificate(ALIAS) as? X509Certificate)
            ?.publicKey ?: return false
        val ks = KeyStore.getInstance("AndroidCAStore").apply { load(null, null) }
        ks.aliases().toList().any { alias ->
            alias.startsWith("user:") &&
                (ks.getCertificate(alias) as? X509Certificate)
                    ?.publicKey?.encoded?.contentEquals(ourKey.encoded) == true
        }
    }.getOrDefault(false)

    /**
     * 为 host 签叶子证书的 SSLContext（有界缓存）。无 CA、域名认不准、
     * 签发任何一步失败都返回 null,调用方退回盲隧道——解密不了
     * 不能变成断网。
     */
    fun sslContextFor(context: Context, host: String): SSLContext? {
        val normalized = normalizeLeafHost(host) ?: return null
        leafCache.get(normalized)?.let { return it }
        synchronized(leafCreateLocks.lockFor(normalized)) {
            leafCache.get(normalized)?.let { return it }
            val created = runCatching { createLeafContext(context, normalized) }
                .getOrNull()
            if (created == null) {
                // 可能是缓存的 CA 配对已坏(密钥被系统作废等):
                // 清掉,下一条连接重读盘上真相,不一直失败到进程死
                cachedCa = null
            }
            return created?.also { leafCache.put(normalized, it) }
        }
    }

    /** 签叶子用的 CA:优先缓存,没缓存才读盘并记下。 */
    private fun caForLeaf(context: Context): Pair<PrivateKey, X509Certificate>? =
        cachedCa ?: loadCa(context)?.also { cachedCa = it }

    private fun createLeafContext(context: Context, host: String): SSLContext? {
        val (caKey, caCert) = caForLeaf(context) ?: return null
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.genKeyPair()
        val now = System.currentTimeMillis()
        // 有效期不越过 CA 本身:叶子比 CA 活得久,客户端照样验不过
        val notBefore = maxOf(now - 86400_000, caCert.notBefore.time)
        val notAfter = minOf(now + 365L * 86400_000, caCert.notAfter.time)
        if (notAfter <= notBefore) return null
        // 序列号别只用毫秒:同毫秒签两张就重号,掺随机数
        val serial = BigInteger.valueOf(now).shiftLeft(32)
            .or(BigInteger.valueOf(
                java.security.SecureRandom().nextInt().toLong() and 0xFFFF_FFFFL))
        val builder = JcaX509v3CertificateBuilder(
            X500Name(caCert.subjectX500Principal.name),
            serial, Date(notBefore), Date(notAfter),
            X500Name("CN=$host"), kp.public
        ).addExtension(Extension.subjectAlternativeName, false,
            GeneralNames(GeneralName(leafSanType(host), host)))
            .addExtension(Extension.basicConstraints, true, BasicConstraints(false))
        val leaf = JcaX509CertificateConverter().getCertificate(
            builder.build(KeyStoreContentSigner(caKey))
        )
        // 叶子私钥只活在内存，自定义 KeyManager 直供，不落任何带口令的容器
        val km = LeafKeyManager(kp.private, arrayOf(leaf, caCert))
        return SSLContext.getInstance("TLS").apply { init(arrayOf<KeyManager>(km), null, null) }
    }

    /**
     * BC 内容签名者适配：AndroidKeyStore 私钥不可导出，BC 自己的签名引擎
     * 拿不到密钥材料，改为攒齐待签字节后走 Signature API 由 KeyStore 签。
     */
    private class KeyStoreContentSigner(private val key: PrivateKey) : ContentSigner {
        private val buffer = ByteArrayOutputStream()
        private val algorithm =
            DefaultSignatureAlgorithmIdentifierFinder().find("SHA256withRSA")

        override fun getAlgorithmIdentifier() = algorithm
        override fun getOutputStream(): OutputStream = buffer
        override fun getSignature(): ByteArray = try {
            Signature.getInstance("SHA256withRSA").apply {
                initSign(key)
                update(buffer.toByteArray())
            }.sign()
        } catch (e: Exception) {
            throw OperatorCreationException("CA 签名失败", e)
        }
    }

    private class LeafKeyManager(
        private val key: PrivateKey,
        private val chain: Array<X509Certificate>
    ) : X509KeyManager {
        override fun getClientAliases(
            keyType: String?, issuers: Array<Principal>?
        ): Array<String>? = null

        override fun chooseClientAlias(
            keyTypes: Array<String>?, issuers: Array<Principal>?, socket: Socket?
        ): String? = null

        override fun getServerAliases(
            keyType: String?, issuers: Array<Principal>?
        ): Array<String> = arrayOf("leaf")

        override fun chooseServerAlias(
            keyType: String?, issuers: Array<Principal>?, socket: Socket?
        ): String = "leaf"

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == "leaf") chain else null

        override fun getPrivateKey(alias: String?): PrivateKey? =
            if (alias == "leaf") key else null
    }
}
