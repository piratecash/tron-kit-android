package io.horizontalsystems.tronkit.transaction

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.protobuf.ByteString
import io.horizontalsystems.hdwalletkit.Utils.sha256
import io.horizontalsystems.tronkit.crypto.Utils
import io.horizontalsystems.tronkit.hexStringToByteArray
import io.horizontalsystems.tronkit.models.Contract
import io.horizontalsystems.tronkit.network.CreatedTransaction
import io.horizontalsystems.tronkit.network.RawData
import io.horizontalsystems.tronkit.network.signedTransaction
import io.horizontalsystems.tronkit.toRawHexString
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.crypto.signers.ECDSASigner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tron.protos.Protocol.Transaction
import java.math.BigInteger

class CreatedTransactionMemoTest {

    private val privateKey = BigInteger("4f3a1c0e5b7d29868a17e2c4f09b6d35127ec8a1b3d5f7092846ac1e3b5d7f91", 16)

    @Test
    fun signAndEncode_transactionWithMemo_nodeRebuildsTheSignedBytes() {
        val decoded = RawTransactionUtils.decode(signAndEncode(CreatedTransactionVector.withMemo())).signedTransaction

        assertEquals(CreatedTransactionVector.MEMO_HEX, decoded.raw_data.data)
        assertNodeAcceptsSignature(decoded.raw_data, decoded.raw_data_hex, decoded.signature.single())
    }

    @Test
    fun signAndEncode_transactionWithoutMemo_nodeRebuildsTheSignedBytes() {
        val encoded = signAndEncode(CreatedTransactionVector.withoutMemo())

        val sentRawData = JsonParser.parseString(encoded.decodeToString()).asJsonObject.getAsJsonObject("raw_data")
        assertFalse(sentRawData.has("data"))
        val decoded = RawTransactionUtils.decode(encoded).signedTransaction
        assertNodeAcceptsSignature(decoded.raw_data, decoded.raw_data_hex, decoded.signature.single())
    }

    private fun signAndEncode(transaction: CreatedTransaction): ByteArray =
        RawTransactionUtils.encode(transaction.signedTransaction(Signer(privateKey).sign(transaction))).raw

    private fun assertNodeAcceptsSignature(rawData: RawData, signedHex: String, signature: String) {
        val rebuilt = rebuildAsNode(rawData)
        assertEquals(signedHex, rebuilt.toRawHexString())

        val verifier = ECDSASigner().apply {
            init(false, ECPublicKeyParameters(Utils.CURVE.g.multiply(privateKey), Utils.CURVE))
        }
        val r = BigInteger(signature.substring(0, 64), 16)
        val s = BigInteger(signature.substring(64, 128), 16)
        assertTrue(verifier.verifySignature(sha256(rebuilt), r, s))
    }

    // A node ignores raw_data_hex and serializes the transaction from raw_data (java-tron Util.packTransaction).
    private fun rebuildAsNode(rawData: RawData): ByteArray = Transaction.raw.newBuilder()
        .addContract(requireNotNull(Contract.from(rawData.contract.single())).proto)
        .setRefBlockBytes(ByteString.copyFrom(rawData.ref_block_bytes.hexStringToByteArray()))
        .setRefBlockHash(ByteString.copyFrom(rawData.ref_block_hash.hexStringToByteArray()))
        .setExpiration(rawData.expiration)
        .setTimestamp(rawData.timestamp)
        .setData(ByteString.copyFrom(rawData.data.orEmpty().hexStringToByteArray()))
        .build()
        .toByteArray()
}

/** A transfer of 100 TRX built outside the kit, with and without a memo. */
internal object CreatedTransactionVector {
    const val OWNER_HEX = "41eca9bc828a3005b9a3b909f2cc5c2a54794de05f"
    const val RECIPIENT_HEX = "41fcce0e356a4bdf657c1a62c343bf965b039e517b"
    val MEMO_HEX = "=:r:thor1dheycdevq39qlkxs2a6wuuzyn4aqxhve4qxtxt:5944047459:uws:100".toByteArray().toRawHexString()

    private const val HEADER_HEX = "0a0227e222085faafa41f460450740a0ccacb5aa34"
    private const val CONTRACT_AND_TIMESTAMP_HEX =
        "5a68080112640a2d747970652e676f6f676c65617069732e636f6d2f70726f746f636f6c2e5472616e73666572436f6e7472616374" +
            "12330a1541eca9bc828a3005b9a3b909f2cc5c2a54794de05f121541fcce0e356a4bdf657c1a62c343bf965b039e517b1880c2d72f" +
            "70c0f7a8b5aa34"

    fun withMemo() = transaction(HEADER_HEX + "5242" + MEMO_HEX + CONTRACT_AND_TIMESTAMP_HEX, """"data": "$MEMO_HEX",""")

    fun withoutMemo() = transaction(HEADER_HEX + CONTRACT_AND_TIMESTAMP_HEX, dataField = "")

    private fun transaction(rawDataHex: String, dataField: String): CreatedTransaction = Gson().fromJson(
        """
        {
          "visible": false,
          "txID": "${sha256(rawDataHex.hexStringToByteArray()).toRawHexString()}",
          "raw_data": {
            $dataField
            "contract": [{
              "parameter": {
                "value": {"owner_address": "$OWNER_HEX", "to_address": "$RECIPIENT_HEX", "amount": 100000000},
                "type_url": "type.googleapis.com/protocol.TransferContract"
              },
              "type": "TransferContract"
            }],
            "ref_block_bytes": "27e2",
            "ref_block_hash": "5faafa41f4604507",
            "expiration": 1798092564000,
            "timestamp": 1798092504000
          },
          "raw_data_hex": "$rawDataHex"
        }
        """,
        CreatedTransaction::class.java
    )
}
