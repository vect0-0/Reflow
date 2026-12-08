package cn.yuegou.storage

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.pdf.PdfRenderer
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Android 8 的 PDFium 会保留上次解析错误；失败的探测进程不能再用于打开下一份文档。 */
class OreoPdfProbe : Service() {
    @Volatile private var failed = false
    private val endpoint = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != IBinder.FIRST_CALL_TRANSACTION || reply == null) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(TOKEN)
            val result = try {
                ParcelFileDescriptor.CREATOR.createFromParcel(data).use { fd -> PdfRenderer(fd).use { it.pageCount } }
            } catch (_: SecurityException) { PASSWORD } catch (_: Exception) { INVALID }
            failed = result <= 0
            reply.writeInt(result)
            return true
        }
    }
    override fun onBind(intent: Intent): IBinder = endpoint
    override fun onUnbind(intent: Intent): Boolean {
        if (failed) Process.killProcess(Process.myPid())
        return false
    }

    companion object {
        private const val TOKEN = "cn.yuegou.storage.OreoPdfProbe"
        private const val PASSWORD = -2
        private const val INVALID = -1

        // 同一时刻只允许一个调用方绑定；失败后等旧进程退出再开始下一次探测。
        @Synchronized internal fun pages(context: Context, descriptor: ParcelFileDescriptor): Int {
            val connected = CountDownLatch(1)
            val dead = CountDownLatch(1)
            val death = IBinder.DeathRecipient { dead.countDown() }
            var binder: IBinder? = null
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, service: IBinder) {
                    binder = service
                    connected.countDown()
                }
                override fun onServiceDisconnected(name: ComponentName) { connected.countDown() }
            }
            if (!context.bindService(Intent(context, OreoPdfProbe::class.java), connection, Context.BIND_AUTO_CREATE)) {
                throw IOException("无法启动 PDF 验证服务")
            }
            var discard = false
            try {
                if (!connected.await(30, TimeUnit.SECONDS)) throw IOException("PDF 验证服务未响应")
                val service = binder ?: throw IOException("PDF 验证服务已断开")
                service.linkToDeath(death, 0)
                val request = Parcel.obtain()
                val reply = Parcel.obtain()
                val result = try {
                    request.writeInterfaceToken(TOKEN)
                    descriptor.writeToParcel(request, 0)
                    if (!service.transact(IBinder.FIRST_CALL_TRANSACTION, request, reply, 0)) throw IOException("PDF 验证失败")
                    reply.readInt()
                } finally { reply.recycle(); request.recycle() }
                discard = result <= 0
                if (result == PASSWORD) throw SecurityException("PDF 需要密码")
                return result
            } finally {
                context.unbindService(connection)
                if (discard) dead.await(5, TimeUnit.SECONDS)
                binder?.let { if (it.isBinderAlive) runCatching { it.unlinkToDeath(death, 0) } }
            }
        }
    }
}
