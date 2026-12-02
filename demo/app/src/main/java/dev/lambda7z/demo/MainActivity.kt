package dev.lambda7z.demo

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.zhaohuaxs.lambda7z.Entry
import io.github.zhaohuaxs.lambda7z.EntryNotFoundException
import io.github.zhaohuaxs.lambda7z.Lambda7z
import io.github.zhaohuaxs.lambda7z.Lambda7zException
import io.github.zhaohuaxs.lambda7z.WrongPasswordException
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 最小消费方：验证 `Archive` 会话 + 流式提取 + 5 态密码判定。
 *
 * 用 Kotlin 写是刻意的——验证「Kotlin 消费方调纯 Java 的 facade」（平台类型、
 * `use {}` 自动关闭、异常子类可见性）没有问题。库本身刻意不用 Kotlin：那会把
 * kotlin-stdlib 与 metadata 版本约束塞给所有消费方。
 *
 * 真实样本从 `getExternalFilesDir(null)/samples` 读（adb push 进去），覆盖
 * zip / rar4 / rar5 / 7z / 加密 / 多种老编码。
 */
class MainActivity : Activity() {

    private lateinit var output: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        output = TextView(this).apply {
            textSize = 11f
            setPadding(24, 24, 24, 24)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(output)
            addView(Button(this@MainActivity).apply {
                text = "再跑一次"
                setOnClickListener { runChecks() }
            })
        }
        setContentView(ScrollView(this).apply { addView(root) })

        runChecks()
    }

    private fun runChecks() {
        // 20 个样本里有一个 53 MB 的固实 rar，必须离开主线程。
        Thread {
            val report = StringBuilder()
            fun line(text: String) {
                report.append(text).append('\n')
                Log.i(TAG, text)
            }
            try {
                Lambda7z.init(cacheDir)
                line("engine = ${Lambda7z.engineName()}   api=${Lambda7z.API_VERSION}")
                runAssets(::line)
                runSamples(::line)
            } catch (error: Throwable) {
                line("致命错误 ${error.javaClass.simpleName}: ${error.message}")
            }
            runOnUiThread { output.text = report }
        }.start()
    }

    /** 随包资产：回归既有行为，不依赖 adb push。 */
    private fun runAssets(line: (String) -> Unit) {
        line("")
        line("## assets")
        for (name in listOf("sample.zip", "plain.7z")) {
            val archive = copyAsset(name)
            val result = outcome {
                Lambda7z.open(archive).use { opened ->
                    val entries = opened.getEntries()
                    val first = entries.firstOrNull { !it.isDirectory }
                    "${entries.size} 项, 首条 -> ${first?.let { opened.readEntry(it).size }} B"
                }
            }
            line("  $name: $result")
        }

        // 头加密 7z：open 阶段就该失败，而不是等到取条目。
        val locked = copyAsset("locked.7z")
        line("  locked.7z 无密码 -> ${outcome { Lambda7z.open(locked).close(); "OK" }}")
        line("  locked.7z 错密码 -> ${outcome { Lambda7z.open(locked, "wrong").close(); "OK" }}")
        line("  locked.7z 对密码 -> ${outcome {
            Lambda7z.open(locked, "123456").use { opened ->
                val first = opened.getEntries().first { !it.isDirectory }
                "${opened.readEntry(first).size} B"
            }
        }}")
    }

    /** 外部样本目录：每种容器 / 编码 / 加密组合各一个。 */
    private fun runSamples(line: (String) -> Unit) {
        val dir = File(getExternalFilesDir(null), "samples")
        val files = dir.walkTopDown().filter { it.isFile }.sortedBy { it.name }.toList()
        line("")
        line("## samples (${files.size}) @ ${dir.absolutePath}")
        files.forEach { file ->
            line("")
            line("== ${file.name}  ${file.length() / 1024} KB")
            probe(file, passwords[file.name], line)
        }
    }

    private fun probe(file: File, password: String?, line: (String) -> Unit) {
        val archive = try {
            Lambda7z.open(file, password)
        } catch (error: WrongPasswordException) {
            line("  open -> WrongPassword (${error.message})")
            line("  isEncrypted=${outcome { Lambda7z.isEncrypted(file) }}")
            return
        } catch (error: Lambda7zException) {
            line("  open -> ${error.reason}: ${error.message} | engine=${error.engineMessage}")
            return
        }

        archive.use { opened ->
            val entries = opened.getEntries()
            line("  entries=${entries.size} encrypted=${opened.isEncrypted()}")
            entries.take(2).forEach { entry ->
                line(
                    "  #${entry.index} ${entry.path}  ${entry.size}B" +
                        " dir=${entry.isDirectory} enc=${entry.isEncrypted}" +
                        " t=${stamp(entry)} raw=${entry.rawNameHex.take(20)}"
                )
            }

            // 三种密码：null / 已知 / 错误
            listOf(null, password, "definitely-wrong").distinct().forEach { candidate ->
                line("  verify(${candidate ?: "null"}) = ${opened.verifyPassword(candidate)}")
            }

            val first = entries.firstOrNull { !it.isDirectory } ?: run {
                line("  没有文件条目")
                return
            }

            // 三条读取路径必须给同样大小：readEntry / openEntry(流式) / extractTo(落盘)
            val target = File(cacheDir, "probe-${file.name.hashCode()}.bin")
            val read = outcome { opened.readEntry(first).size }
            val streamed = outcome { opened.openEntry(first).use { it.readBytes().size } }
            val written = outcome {
                opened.extractTo(first, target)
                target.length()
            }
            target.delete()
            line("  read=$read  stream=$streamed  file=$written")

            // 回退匹配链：raw / index / 缺失
            line("  find(raw)=${outcome { opened.findEntry(null, first.rawNameHex, -1, null).index }}")
            line("  find(index)=${outcome { opened.findEntry(null, null, first.index, null).index }}")
            line("  find(缺失)=${outcome { opened.findEntry("no/such/entry.xml").index }}")

            // 固实归档的第 2 个文件。
            entries.filter { !it.isDirectory }.getOrNull(1)?.let { second ->
                line("  read(#${second.index})=${outcome { opened.readEntry(second).size }}")
            }
        }

        // close 之后再调用应当立刻失败，而不是读到半个归档。
        line("  after close: ${outcome { archive.getEntries().size }}")
    }

    private fun outcome(block: () -> Any?): String =
        try {
            block().toString()
        } catch (error: EntryNotFoundException) {
            "EntryNotFound"
        } catch (error: WrongPasswordException) {
            "WrongPassword"
        } catch (error: Lambda7zException) {
            "err:${error.reason}"
        } catch (error: Throwable) {
            error.javaClass.simpleName
        }

    // hasXxx() 不是 bean getter，Kotlin 不会映射成属性，必须当方法调。
    private fun stamp(entry: Entry): String =
        if (!entry.hasModifiedTime()) {
            "?"
        } else {
            SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(entry.modifiedEpochMillis))
        }

    private fun copyAsset(name: String): File {
        val target = File(cacheDir, name)
        assets.open(name).use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        return target
    }

    private companion object {
        const val TAG = "Lambda7zDemo"

        /** 只有这两个样本知道密码，其余留 null。 */
        val passwords = mapOf(
            "密码测试123.7z" to "123",
            "Legal High旧版弹幕（s1+s2+sp）密码1234。胜利即是正义 李狗嗨.zip" to "1234",
        )
    }
}
