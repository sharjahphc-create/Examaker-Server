package com.exammaker.engine

import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.Ed25519KeyPair
import com.exammaker.engine.crypto.ReceiptSigner
import com.exammaker.engine.crypto.VerificationCode
import com.exammaker.engine.model.Receipt
import com.exammaker.engine.model.ShortAnswerPayload
import com.exammaker.engine.model.SingleChoicePayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContractTestVectorsTest {

  @Test
  fun `reproduces verificationCode test vector CZPR-PZS3`() {
    val code = VerificationCode.compute(
      joinCode = "K7M2QX",
      fingerprintHex = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90",
    )
    assertEquals("CZPR-PZS3", code)
  }

  @Test
  fun `reproduces answersHash test vector bd67a918`() {
    val answers = mapOf(
      "q2" to ShortAnswerPayload(text = "Cairo"),
      "q1" to SingleChoicePayload(selected = "b"),
      "q3" to SingleChoicePayload(cleared = true),
    )
    val hash = CanonicalJson.computeAnswersSha256Hex(answers)
    assertEquals(
      "bd67a918c3bcea577b42da08ea5c096d51d7f1394aec5fc04589b0a7e0be3b49",
      hash,
    )
  }

  @Test
  fun `reproduces Ed25519 receiptSignature test vector and rejects modified receipt`() {
    val seed = ByteArray(32) { it.toByte() }
    val keyPair = Ed25519KeyPair.fromSeed(seed)

    assertEquals(
      "A6EHv_POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg",
      keyPair.publicKeyBase64Url(),
    )

    val receipt = ReceiptSigner.signReceipt(
      keyPair = keyPair,
      receiptId = "rcpt_0001",
      examId = "exam_math_q1",
      studentId = "S1001",
      submissionId = "sub_0001",
      serverTimestampMs = 1765526400000L,
      answersSha256Hex = "bd67a918c3bcea577b42da08ea5c096d51d7f1394aec5fc04589b0a7e0be3b49",
      serverFinalized = false,
    )

    assertEquals(
      "6o1CMjAOnnFCP6x4oge7wU35qjwh-iOrDFdlpPiZkrEjMBEJAVF9IQlTKn2QPQBdmG2ghvRvHImihmVC8zFfDA",
      receipt.signature,
    )
    assertTrue(ReceiptSigner.verifyReceipt(receipt, keyPair.publicKeyBase64Url()))

    // Modified receipts MUST fail verification
    assertFalse(
      ReceiptSigner.verifyReceipt(
        receipt.copy(serverTimestampMs = receipt.serverTimestampMs + 1),
        keyPair.publicKeyBase64Url(),
      ),
    )
    assertFalse(
      ReceiptSigner.verifyReceipt(
        receipt.copy(studentId = "S1002"),
        keyPair.publicKeyBase64Url(),
      ),
    )
    assertFalse(
      ReceiptSigner.verifyReceipt(
        receipt.copy(answersSha256Hex = "0".repeat(64)),
        keyPair.publicKeyBase64Url(),
      ),
    )
    assertFalse(
      ReceiptSigner.verifyReceipt(
        Receipt(
          receiptVersion = receipt.receiptVersion,
          receiptId = receipt.receiptId,
          examId = receipt.examId,
          studentId = receipt.studentId,
          submissionId = receipt.submissionId,
          serverTimestampMs = receipt.serverTimestampMs,
          answersSha256Hex = receipt.answersSha256Hex,
          serverFinalized = receipt.serverFinalized,
          signatureAlgorithm = receipt.signatureAlgorithm,
          signature = receipt.signature.dropLast(2) + "AA",
        ),
        keyPair.publicKeyBase64Url(),
      ),
    )
  }
}
