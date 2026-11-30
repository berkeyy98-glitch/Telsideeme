package tr.telsiz.uv5r

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.widget.*
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var csv: EditText
    private lateinit var log: TextView
    private var image: ByteArray? = null
    private val ACK: Byte = 6
    private val X = 'X'.code.toByte()
    private val S = 'S'.code.toByte()

    // Bilinen UV-5R ailesi el sıkışma dizileri (sırayla denenir)
    private val magics = listOf(
        intArrayOf(0x50, 0xBB, 0xFF, 0x01, 0x25, 0x98, 0x4D),
        intArrayOf(0x50, 0xBB, 0xFF, 0x20, 0x12, 0x07, 0x25),
        intArrayOf(0x50, 0xBB, 0xFF, 0x20, 0x13, 0x01, 0x05),
        intArrayOf(0x50, 0xBB, 0xFF, 0x12, 0x03, 0x98, 0x4D),
        intArrayOf(0x50, 0xBB, 0xFF, 0x20, 0x12, 0x08, 0x23)
    ).map { a -> ByteArray(a.size) { a[it].toByte() } }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 64, 32, 32) }
        csv = EditText(this).apply {
            hint = "Web aracından kopyaladığın CHIRP CSV’sini buraya yapıştır"
            minLines = 8; gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val read = Button(this).apply { text = "1) Telsizden oku ve yedekle"; setOnClickListener { doRead() } }
        val write = Button(this).apply { text = "2) CSV’yi telsize yaz"; setOnClickListener { doWrite() } }
        log = TextView(this)
        root.addView(csv); root.addView(read); root.addView(write)
        root.addView(ScrollView(this).apply { addView(log) })
        setContentView(root)
        say("Telsizi kapat, kabloyu tak, telsizi aç (sesi orta seviyede tut).")
    }

    private fun say(s: String) = runOnUiThread { log.append(s + "\n") }

    private fun openPort(): UsbSerialPort? {
        val um = getSystemService(USB_SERVICE) as UsbManager
        val drv = UsbSerialProber.getDefaultProber().findAllDrivers(um).firstOrNull()
        if (drv == null) { say("Kablo bulunamadı. OTG desteğini ve kablo çipini kontrol et."); return null }
        if (!um.hasPermission(drv.device)) {
            val pi = PendingIntent.getBroadcast(this, 0, Intent("tr.telsiz.USB").setPackage(packageName), PendingIntent.FLAG_MUTABLE)
            um.requestPermission(drv.device, pi)
            say("USB iznini onayla, sonra düğmeye tekrar bas."); return null
        }
        val conn = um.openDevice(drv.device) ?: run { say("USB açılamadı."); return null }
        return drv.ports[0].also {
            it.open(conn)
            it.setParameters(9600, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        }
    }

    private fun rd(p: UsbSerialPort, n: Int, ms: Int = 1500): ByteArray {
        val out = ByteArray(n); var got = 0
        val end = SystemClock.uptimeMillis() + ms
        val buf = ByteArray(64)
        while (got < n && SystemClock.uptimeMillis() < end) {
            val k = p.read(buf, 100)
            if (k > 0) { val c = minOf(k, n - got); System.arraycopy(buf, 0, out, got, c); got += c }
        }
        return out.copyOf(got)
    }

    private fun ident(p: UsbSerialPort): Boolean {
        for (m in magics) {
            try { p.purgeHwBuffers(true, true) } catch (_: Exception) {}
            p.write(m, 1000)
            val a = rd(p, 1, 800)
            if (a.size == 1 && a[0] == ACK) {
                p.write(byteArrayOf(2), 1000)
                if (rd(p, 8, 1500).isEmpty()) continue
                p.write(byteArrayOf(ACK), 1000); rd(p, 1, 800)
                return true
            }
        }
        return false
    }

    private fun download(p: UsbSerialPort): ByteArray? {
        val img = ByteArray(0x1800)
        for (a in 0 until 0x1800 step 0x40) {
            p.write(byteArrayOf(S, (a shr 8).toByte(), a.toByte(), 0x40), 1000)
            val h = rd(p, 4)
            if (h.size < 4 || h[0] != X) return null
            val d = rd(p, 0x40)
            if (d.size < 0x40) return null
            System.arraycopy(d, 0, img, a, 0x40)
            p.write(byteArrayOf(ACK), 1000); rd(p, 1, 300)
            if (a % 0x400 == 0) say("Okunuyor: %${a * 100 / 0x1800}")
        }
        return img
    }

    private fun upload(p: UsbSerialPort, img: ByteArray): Boolean {
        for (r in listOf(0x0000..0x0800, 0x1000..0x17F0)) for (a in r step 0x10) {
            p.write(byteArrayOf(X, (a shr 8).toByte(), a.toByte(), 0x10) + img.copyOfRange(a, a + 0x10), 1000)
            val k = rd(p, 1, 1000)
            if (k.isEmpty() || k[0] != ACK) { say("Adres 0x%04X onaylanmadı.".format(a)); return false }
        }
        return true
    }

    private fun bcd(mhz: Double): ByteArray {
        var v = Math.round(mhz * 100000)
        return ByteArray(4) { val d = (v % 100).toInt(); v /= 100; (((d / 10) shl 4) or (d % 10)).toByte() }
    }

    private fun patch(img: ByteArray, text: String): Int {
        var n = 0
        val rows = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("Location") }
        for (r in rows.take(100)) {
            val c = r.split(",")
            if (c.size < 13) continue
            val rx = c[2].toDoubleOrNull() ?: continue
            if (!(rx in 136.0..174.0 || rx in 400.0..520.0)) { say("Atlandı (UV-5R aralığı dışı): ${c[2]}"); continue }
            val off = c[4].toDoubleOrNull() ?: 0.0
            val tx = when (c[3]) { "+" -> rx + off; "-" -> rx - off; else -> rx }
            val b = 0x0008 + n * 16
            System.arraycopy(bcd(rx), 0, img, b, 4)
            System.arraycopy(bcd(tx), 0, img, b + 4, 4)
            val tone = if (c[5] == "Tone") Math.round((c[6].toDoubleOrNull() ?: 0.0) * 10).toInt() else 0
            img[b + 8] = 0; img[b + 9] = 0
            img[b + 10] = tone.toByte(); img[b + 11] = (tone shr 8).toByte()
            img[b + 12] = (if (rx >= 400) 0x10 else 0).toByte()
            img[b + 13] = 0
            img[b + 14] = 1 // düşük güç
            img[b + 15] = ((if (c[12] == "NFM") 0 else 0x40) or 0x04).toByte() // FM geniş + tarama açık
            val nb = 0x1008 + n * 16
            val nm = c[1].uppercase(Locale.ENGLISH).map {
                when (it) { 'Ç' -> 'C'; 'Ğ' -> 'G'; 'İ' -> 'I'; 'Ö' -> 'O'; 'Ş' -> 'S'; 'Ü' -> 'U'; else -> it }
            }.filter { it.code in 0x20..0x7E }.take(6)
            for (i in 0 until 6) img[nb + i] = if (i < nm.length) nm[i].code.toByte() else 0xFF.toByte()
            n++
        }
        return n
    }

    private fun doRead() = thread {
        val p = openPort() ?: return@thread
        try {
            if (!ident(p)) { say("Telsiz yanıt vermedi. Kablo, ses seviyesi ve model kontrolü yap."); return@thread }
            val img = download(p) ?: run { say("Okuma yarım kaldı."); return@thread }
            image = img
            val f = File(getExternalFilesDir(null), "yedek-${System.currentTimeMillis()}.img")
            f.writeBytes(img)
            say("Tamam. Yedek: ${f.absolutePath}")
        } catch (e: Exception) { say("Hata: ${e.message}") } finally { try { p.close() } catch (_: Exception) {} }
    }

    private fun doWrite() = thread {
        val img = image?.copyOf() ?: run { say("Önce 1) ile telsizi okuyup yedekle."); return@thread }
        val n = patch(img, csv.text.toString())
        if (n == 0) { say("Yazılacak geçerli kanal yok."); return@thread }
        val p = openPort() ?: return@thread
        try {
            if (!ident(p)) { say("Telsiz yanıt vermedi."); return@thread }
            say("$n kanal yazılıyor, kabloyu çıkarma...")
            if (upload(p, img)) say("Bitti. Telsizi kapatıp aç.") else say("Yazma başarısız. Yedek dosyasıyla CHIRP’ten geri yükleyebilirsin.")
        } catch (e: Exception) { say("Hata: ${e.message}") } finally { try { p.close() } catch (_: Exception) {} }
    }
}
