package sk.dokladysken.app.model

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

enum class TargetBucket(val label: String, val code: String) {
    FIRMA_A("Firma A", "FIRMA_A"),
    FIRMA_B("Firma B", "FIRMA_B"),
    FIRMA_B_PHM("Firma B – PHM", "FIRMA_B_PHM")
}

enum class DocType(val label: String, val code: String) {
    BLOCEK("Bloček", "BLOCEK"),
    FAKTURA("Faktúra", "FAKTURA")
}

enum class PaymentMethod(val label: String, val code: String) {
    KARTA("Karta", "KARTA"),
    HOTOVOST("Hotovosť", "HOTOVOST"),
    PREVOD("Prevod", "PREVOD")
}

data class DocMetadata(
    val bucket: TargetBucket = TargetBucket.FIRMA_A,
    val docType: DocType = DocType.BLOCEK,
    val payment: PaymentMethod = PaymentMethod.KARTA
) {
    fun buildFileName(pageCount: Int? = null): String {
        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"))
        val pagesPart = pageCount?.let { "__${it}p" } ?: ""
        return "${timestamp}__${bucket.code}__${docType.code}__${payment.code}${pagesPart}.pdf"
    }

    companion object {
        fun extractBucketCode(fileName: String): String {
            val parts = fileName.split("__")
            val candidate = parts.getOrNull(1)
            return if (TargetBucket.entries.any { it.code == candidate }) {
                candidate!!
            } else {
                TargetBucket.FIRMA_A.code
            }
        }
    }
}
