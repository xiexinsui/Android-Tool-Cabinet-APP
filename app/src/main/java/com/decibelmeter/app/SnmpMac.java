package com.decibelmeter.app;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * SNMP v1 读网关 ARP 表（UDP 161），把整个网段的 IP→MAC 一次问出来。
 *
 * 为什么需要这一路：NetBIOS NBSTAT 只应答开了文件共享的 Windows/Samba，mDNS TXT 基本只有
 * Apple 系设备带，SSDP 描述里的 MAC 字段多数设备干脆不写，`/proc/net/arp` 又自 Android 10
 * 起被 SELinux 拦住。结果是路由器、NAS 和防火墙默认的 Win11 全都拿不到 MAC。ARP 表是路由器
 * 替整段维护的，一个 IP 都不落，所以问一次网关比问每台设备各自配合要可靠得多。
 *
 * 只 walk IP-MIB 的 ipNetToMediaPhysAddress（1.3.6.1.2.1.4.22.1.3）。实例尾缀是
 * {@code <ifIndex>.<a>.<b>.<c>.<d>}，IPv4 直接从 OID 末四段读、MAC 就是列值本身，一趟拿全
 * 两个字段，不必再走 4.22.1.2。桥 MIB 的 dot1dTpFdbAddress 只有 MAC↔端口、还要再 join 两张
 * 表才能对上 IP，且大量家用路由不实现它，因此不做。
 *
 * 报文是手写的 BER 最小子集（RFC 1157 + RFC 4293，不依赖任何 SNMP 库）：编解码两侧都支持长
 * 格式长度，响应里的 varbind 列表经常超过 127 字节，只认短格式会在整表应答时直接解析失败。
 *
 * 前提是路由器在 LAN 侧开着 SNMP v1 且 community 为 public；关着时这里只会拿到 TIMEOUT，
 * 由界面提示用户，不做任何重试轰炸。community 绝不进日志、也不参与 toString。
 */
final class SnmpMac {

    private static final int TAG_INTEGER = 0x02;
    private static final int TAG_OCTET_STRING = 0x04;
    private static final int TAG_NULL = 0x05;
    private static final int TAG_OID = 0x06;
    private static final int TAG_SEQUENCE = 0x30;
    private static final int TAG_GET_RESPONSE = 0xA0;
    private static final int TAG_GETNEXT_REQUEST = 0xA2;
    private static final int TAG_NO_SUCH_OBJECT = 0x80;
    private static final int TAG_NO_SUCH_INSTANCE = 0x81;
    private static final int TAG_END_OF_MIB_VIEW = 0x82;
    /** v2c 代理才用得上：v1 里团体名不对一般是干脆不答，而不是回这个. */
    private static final int AUTH_ERROR = 6;

    private static final int PORT = 161;
    private static final int MAX_DATAGRAM = 9216;
    private static final int MAX_ROUNDS = 64;
    private static final int MAX_VARBINDS = 64;
    private static final int MAC_LENGTH = 6;
    /** ARP 表实例 OID 的前缀，判定「还在不在这一张表里」. */
    private static final String ARP_OID = "1.3.6.1.2.1.4.22.1.3";
    private static final String ARP_PREFIX = ARP_OID + ".";

    static final String DEFAULT_COMMUNITY = "public";
    /** 比 NBNS 的 700ms 宽松：目标是同时在做 NAT、可能还是 Wi-Fi AP 的家用路由器. */
    static final int ARP_TIMEOUT_MS = 1500;
    static final int MAX_ENTRIES = 1024;

    private static final AtomicInteger QUERY_ID = new AtomicInteger();
    private static final byte[] EMPTY = new byte[0];

    /** 走一遍 ARP 表的结果；失败原因必须分得开，界面上的提示全靠它. */
    enum Status {
        /** 至少拿到一条可用 MAC. */
        OK,
        /** 一个包都没收到：多半是网关没开 SNMP. */
        TIMEOUT,
        /** 网关明确回了 authError：团体名不对. */
        REJECTED,
        /** 表是空的，或者所有条目都没有可用 MAC. */
        EMPTY,
        /** 报文解析不了，或子 ID 越界. */
        MALFORMED,
        /** 触达轮数/条目上限或中途超时，只拿到一部分. */
        PARTIAL,
        /** 没有网关地址，压根没发包. */
        NO_GATEWAY
    }

    static final class Result {
        final Status status;
        /** 规范化后的 IP→MAC，只包含六位网卡地址有效的条目. */
        final Map<String, String> byIp;
        /** 实际发出的 GETNEXT 轮数. */
        final int rounds;
        /** 在表里但值不能用的条目数（InfiniBand 之类的非 6 字节地址）. */
        final int skipped;

        Result(Status status, Map<String, String> byIp, int rounds, int skipped) {
            this.status = status;
            this.byIp = byIp;
            this.rounds = rounds;
            this.skipped = skipped;
        }

        boolean hasAnything() {
            return !byIp.isEmpty();
        }

        /** 刻意不打印 community，也不打印整张表：日志里留一条 MAC 就是用户的网卡. */
        @Override
        public String toString() {
            return "SnmpMac{" + status + ", entries=" + byIp.size()
                    + ", rounds=" + rounds + ", skipped=" + skipped + '}';
        }
    }

    /** 单个 varbind：OID 已点分还原，值是原始内容. */
    private static final class Varbind {
        final String oid;
        final int tag;
        final byte[] value;

        Varbind(String oid, int tag, byte[] value) {
            this.oid = oid;
            this.tag = tag;
            this.value = value;
        }
    }

    private static final class Response {
        /** {@link Status#OK} 或 {@link Status#MALFORMED}；error-status 单独带出去由 walk 判断. */
        final Status status;
        final int errorStatus;
        final List<Varbind> varbinds;

        Response(Status status, int errorStatus, List<Varbind> varbinds) {
            this.status = status;
            this.errorStatus = errorStatus;
            this.varbinds = varbinds;
        }

        static Response of(Status status) {
            return new Response(status, 0, new ArrayList<Varbind>());
        }
    }

    private SnmpMac() {
    }

    /**
     * 从 {@code gatewayIp} 拉 ARP 表。任何异常都收敛成 {@link Status}，调用方只关心结果.
     *
     * @param community SNMP 团体名；为空时按 {@link #DEFAULT_COMMUNITY} 处理
     */
    static Result walkArp(String gatewayIp, String community, int timeoutMs, int maxEntries) {
        Map<String, String> byIp = new LinkedHashMap<>();
        if (!isIpv4Literal(gatewayIp)) {
            return new Result(Status.NO_GATEWAY, byIp, 0, 0);
        }
        String group = community == null || community.isEmpty()
                ? DEFAULT_COMMUNITY : community;
        int entries = maxEntries > 0 ? maxEntries : MAX_ENTRIES;
        byte[] address = octets(gatewayIp);
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setSoTimeout(timeoutMs > 0 ? timeoutMs : ARP_TIMEOUT_MS);
            int requestId = QUERY_ID.incrementAndGet();
            InetAddress target = InetAddress.getByAddress(address);
            String cursor = ARP_OID;
            int rounds = 0;
            int skipped = 0;
            boolean answered = false;
            boolean exhausted = false;
            byte[] buffer = new byte[MAX_DATAGRAM];
            while (rounds < MAX_ROUNDS && byIp.size() < entries && !exhausted) {
                byte[] request = encodeGetNext(requestId, group, cursor);
                socket.send(new DatagramPacket(request, request.length, target, PORT));
                rounds++;
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException e) {
                    break;
                }
                // 应答源地址必须就是网关：多地址设备与 VRRP 场景下错位的包不能信
                if (!isSameAddress(packet.getAddress(), address)) {
                    continue;
                }
                Response response = parseGetNext(buffer, packet.getLength(), requestId);
                if (response.status != Status.OK) {
                    continue;
                }
                if (response.errorStatus != 0) {
                    // v1 的 error-status：2 是 noSuchName（问到底或表里没有），1 是 tooBig；
                    // 团体名不对的纯 v1 设备通常干脆不答，那条路落在 TIMEOUT。只有 v2c 代理
                    // 会把 authError(6) 用在 v1 报文上，那才真的是 community 被拒
                    Status status = response.errorStatus == AUTH_ERROR && byIp.isEmpty()
                            ? Status.REJECTED
                            : byIp.isEmpty() ? Status.EMPTY : Status.OK;
                    return new Result(status, byIp, rounds, skipped);
                }
                if (response.varbinds.isEmpty()) {
                    continue;
                }
                answered = true;
                String lastOid = cursor;
                for (Varbind varbind : response.varbinds) {
                    if (varbind.tag == TAG_END_OF_MIB_VIEW
                            || varbind.tag == TAG_NO_SUCH_OBJECT
                            || varbind.tag == TAG_NO_SUCH_INSTANCE
                            || !varbind.oid.startsWith(ARP_PREFIX)) {
                        // 出子树就是表走完了；OID 恰好等于裸表 OID 说明设备没有前进，同样必须停
                        exhausted = true;
                        break;
                    }
                    if (byIp.size() >= entries) {
                        // 一包里塞进来的条目超过上限时也要真的截住，不能只挡循环开头
                        break;
                    }
                    lastOid = varbind.oid;
                    String ip = ipFromOid(varbind.oid);
                    String mac = ip == null ? null : macFromValue(varbind);
                    if (mac == null) {
                        skipped++;
                    } else if (!byIp.containsKey(ip)) {
                        byIp.put(ip, mac);
                    }
                }
                // 游标没有前进就继续发同一个 OID，只会原地打转
                if (!exhausted && lastOid.equals(cursor)) {
                    break;
                }
                cursor = lastOid;
            }
            Status status;
            if (!byIp.isEmpty()) {
                status = rounds >= MAX_ROUNDS || byIp.size() >= entries ? Status.PARTIAL : Status.OK;
            } else if (!answered) {
                // 一个像样的应答都没收到，最常见的原因就是网关没开 SNMP
                status = Status.TIMEOUT;
            } else {
                status = Status.EMPTY;
            }
            return new Result(status, byIp, rounds, skipped);
        } catch (Exception e) {
            // 端口不可达、路由不通、报文越界都只当作「这一路问不到」
            return new Result(Status.MALFORMED, byIp, 0, 0);
        } finally {
            if (socket != null) {
                socket.close();
            }
        }
    }

    /**
     * 解析一个 GetResponse。request-id 不匹配、报文跑偏都回 {@link Status#MALFORMED}，由调用方
     * 当作「这个包不看」继续等下一个：链路噪声与上一轮迟到的应答都会走到这条分支.
     */
    private static Response parseGetNext(byte[] buffer, int length, int expectRequestId) {
        Reader reader = new Reader(buffer, length);
        Tlv message = reader.read();
        if (message == null || message.tag != TAG_SEQUENCE) {
            return Response.of(Status.MALFORMED);
        }
        Reader body = message.nested();
        if (body.read() == null) {
            return Response.of(Status.MALFORMED);           // version
        }
        if (body.read() == null) {
            return Response.of(Status.MALFORMED);           // community
        }
        Tlv pdu = body.read();
        if (pdu == null || pdu.tag != TAG_GET_RESPONSE) {
            return Response.of(Status.MALFORMED);
        }
        Reader pduReader = pdu.nested();
        Tlv id = pduReader.read();
        if (id == null || id.tag != TAG_INTEGER || readInteger(id.content) != expectRequestId) {
            return Response.of(Status.MALFORMED);
        }
        Tlv errorStatus = pduReader.read();
        if (errorStatus == null || errorStatus.tag != TAG_INTEGER) {
            return Response.of(Status.MALFORMED);
        }
        pduReader.read();                                    // error-index，只用于定位，这里用不上
        Tlv list = pduReader.read();
        if (list == null || list.tag != TAG_SEQUENCE) {
            return Response.of(Status.MALFORMED);
        }
        if (readInteger(errorStatus.content) != 0) {
            // 回答了就说明这一路通；error-status 的语义交给 walkArp 判，那里知道已经攒了几条
            return new Response(Status.OK, (int) readInteger(errorStatus.content),
                    new ArrayList<Varbind>());
        }
        Reader listReader = list.nested();
        List<Varbind> varbinds = new ArrayList<>();
        while (varbinds.size() < MAX_VARBINDS) {
            Tlv varbind = listReader.read();
            if (varbind == null || varbind.tag != TAG_SEQUENCE) {
                break;
            }
            Reader entry = varbind.nested();
            Tlv oid = entry.read();
            Tlv value = entry.read();
            if (oid == null || value == null || oid.tag != TAG_OID) {
                break;
            }
            String dotted = decodeOid(oid.content);
            if (dotted == null) {
                return Response.of(Status.MALFORMED);
            }
            varbinds.add(new Varbind(dotted, value.tag, value.content));
        }
        return varbinds.isEmpty() ? Response.of(Status.MALFORMED)
                : new Response(Status.OK, 0, varbinds);
    }

    /** 表内条目的 MAC 值：只认 6 字节网卡地址，InfiniBand 之类一律不要. */
    private static String macFromValue(Varbind varbind) {
        if (varbind.tag != TAG_OCTET_STRING || varbind.value.length != MAC_LENGTH) {
            return null;
        }
        StringBuilder hex = new StringBuilder(MAC_LENGTH * 3 - 1);
        for (int i = 0; i < varbind.value.length; i++) {
            if (i > 0) {
                hex.append(':');
            }
            int b = varbind.value[i] & 0xFF;
            hex.append(Character.forDigit(b >>> 4, 16)).append(Character.forDigit(b & 0x0F, 16));
        }
        return LanMac.normalizeOrNullAllZero(hex.toString());
    }

    /** 实例尾缀 {@code <ifIndex>.<a>.<b>.<c>.<d>}：IP 藏在 OID 末四段里. */
    private static String ipFromOid(String oid) {
        if (!oid.startsWith(ARP_PREFIX)) {
            return null;
        }
        String[] parts = oid.substring(ARP_PREFIX.length()).split("\\.");
        if (parts.length != 5) {
            return null;
        }
        StringBuilder ip = new StringBuilder();
        for (int i = 1; i < 5; i++) {
            int octet;
            try {
                octet = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                return null;
            }
            if (octet < 0 || octet > 255) {
                return null;
            }
            if (ip.length() > 0) {
                ip.append('.');
            }
            ip.append(octet);
        }
        return ip.toString();
    }

    private static byte[] encodeGetNext(int requestId, String community, String oid) {
        ByteArrayOutputStream varbind = new ByteArrayOutputStream();
        writeTlv(varbind, TAG_OID, encodeOid(oid));
        writeTlv(varbind, TAG_NULL, EMPTY);
        ByteArrayOutputStream list = new ByteArrayOutputStream();
        writeTlv(list, TAG_SEQUENCE, varbind.toByteArray());
        ByteArrayOutputStream pdu = new ByteArrayOutputStream();
        writeTlv(pdu, TAG_INTEGER, encodeInteger(requestId));
        writeTlv(pdu, TAG_INTEGER, new byte[]{0});
        writeTlv(pdu, TAG_INTEGER, new byte[]{0});
        writeTlv(pdu, TAG_SEQUENCE, list.toByteArray());
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeTlv(body, TAG_INTEGER, new byte[]{0});                     // version = v1
        writeTlv(body, TAG_OCTET_STRING, community.getBytes(StandardCharsets.UTF_8));
        writeTlv(body, TAG_GETNEXT_REQUEST, pdu.toByteArray());
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        writeTlv(message, TAG_SEQUENCE, body.toByteArray());
        return message.toByteArray();
    }

    private static void writeTlv(ByteArrayOutputStream out, int tag, byte[] content) {
        out.write(tag);
        int length = content.length;
        // 长格式：家用路由一次答满整张表时，varbind 列表很容易就超过 127 字节
        if (length < 128) {
            out.write(length);
        } else if (length < 256) {
            out.write(0x81);
            out.write(length);
        } else if (length < 65536) {
            out.write(0x82);
            out.write((length >>> 8) & 0xFF);
            out.write(length & 0xFF);
        } else {
            throw new IllegalArgumentException("SNMP 内容过长");
        }
        out.write(content, 0, content.length);
    }

    /** 最紧凑的两补码 INTEGER. */
    private static byte[] encodeInteger(long value) {
        for (int bytes = 1; bytes <= 4; bytes++) {
            long min = -(1L << (bytes * 8 - 1));
            long max = (1L << (bytes * 8 - 1)) - 1;
            if (value >= min && value <= max) {
                byte[] out = new byte[bytes];
                long remaining = value;
                for (int i = bytes - 1; i >= 0; i--) {
                    out[i] = (byte) (remaining & 0xFF);
                    remaining >>= 8;
                }
                return out;
            }
        }
        return new byte[]{0};
    }

    private static long readInteger(byte[] content) {
        if (content.length == 0) {
            return 0;
        }
        long value = (content[0] & 0x80) != 0 ? -1L : 0L;
        for (byte b : content) {
            value = (value << 8) | (b & 0xFF);
        }
        return value;
    }

    /**
     * 前两个子 ID 合并成一字节（1.3 → 43），其余每个子 ID 走 base-128：ifIndex 与 IP 段都可能
     * 大于等于 128，直接写单字节会得到另一个 OID.
     */
    private static byte[] encodeOid(String dotted) {
        String[] parts = dotted.split("\\.");
        if (parts.length < 2) {
            throw new IllegalArgumentException("OID 至少要有两个子 ID");
        }
        int first = Integer.parseInt(parts[0]);
        int second = Integer.parseInt(parts[1]);
        if (first > 2 || second > 39) {
            throw new IllegalArgumentException("OID 前两个子 ID 超出范围");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(first * 40 + second);
        for (int i = 2; i < parts.length; i++) {
            writeBase128(out, Long.parseLong(parts[i]));
        }
        return out.toByteArray();
    }

    private static void writeBase128(ByteArrayOutputStream out, long value) {
        byte[] groups = new byte[5];
        int count = 0;
        groups[count++] = (byte) (value & 0x7F);
        value >>>= 7;
        while (value > 0) {
            groups[count++] = (byte) ((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        for (int i = count - 1; i >= 0; i--) {
            out.write(groups[i]);
        }
    }

    private static String decodeOid(byte[] content) {
        if (content.length == 0) {
            return null;
        }
        int first = content[0] & 0xFF;
        int a = Math.min(first / 40, 2);
        int b = first - a * 40;
        StringBuilder out = new StringBuilder().append(a).append('.').append(b);
        long value = 0;
        for (int i = 1; i < content.length; i++) {
            int b0 = content[i] & 0xFF;
            value = (value << 7) | (b0 & 0x7F);
            if (value > 0xFFFFFFFFL) {
                return null;
            }
            if ((b0 & 0x80) == 0) {
                out.append('.').append(value);
                value = 0;
            }
        }
        return out.toString();
    }

    private static boolean isIpv4Literal(String text) {
        return text != null && octets(text) != null;
    }

    /** 只接受点分 IPv4：网关字段一旦是主机名，getByName 会先做一次 DNS，白等. */
    private static byte[] octets(String text) {
        String[] parts = text.trim().split("\\.");
        if (parts.length != 4) {
            return null;
        }
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
            for (int j = 0; j < part.length(); j++) {
                if (part.charAt(j) < '0' || part.charAt(j) > '9') {
                    return null;
                }
            }
            int value = Integer.parseInt(part);
            if (value > 255) {
                return null;
            }
            out[i] = (byte) value;
        }
        return out;
    }

    private static boolean isSameAddress(InetAddress address, byte[] expected) {
        if (address == null) {
            return false;
        }
        byte[] actual = address.getAddress();
        if (actual == null || actual.length != expected.length) {
            return false;
        }
        for (int i = 0; i < actual.length; i++) {
            if (actual[i] != expected[i]) {
                return false;
            }
        }
        return true;
    }

    /** 一个 TLV. */
    private static final class Tlv {
        final int tag;
        final byte[] content;

        Tlv(int tag, byte[] content) {
            this.tag = tag;
            this.content = content;
        }

        Reader nested() {
            return new Reader(content, content.length);
        }
    }

    /** 越界一律回 null，不抛：设备返回的报文坏掉是常态. */
    private static final class Reader {
        private final byte[] buffer;
        private final int end;
        private int position;

        Reader(byte[] buffer, int length) {
            this.buffer = buffer;
            this.end = length;
        }

        Tlv read() {
            if (position >= end) {
                return null;
            }
            int tag = buffer[position++] & 0xFF;
            int length = readLength();
            if (length < 0 || position + length > end) {
                return null;
            }
            byte[] content = new byte[length];
            System.arraycopy(buffer, position, content, 0, length);
            position += length;
            return new Tlv(tag, content);
        }

        private int readLength() {
            if (position >= end) {
                return -1;
            }
            int first = buffer[position++] & 0xFF;
            if (first < 128) {
                return first;
            }
            int bytes = first & 0x7F;
            // 0x80 是 indefinite length，SNMP 里不该出现；超过 4 字节长度的报文一定是跑偏了
            if (bytes == 0 || bytes > 4 || position + bytes > end) {
                return -1;
            }
            int length = 0;
            for (int i = 0; i < bytes; i++) {
                length = (length << 8) | (buffer[position++] & 0xFF);
                if (length < 0) {
                    return -1;
                }
            }
            return length;
        }
    }
}
