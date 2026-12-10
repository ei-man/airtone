package com.airtone.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vectors from srptools and Python `cryptography`, the stack pyatv pairs with. */
class HapCryptoTest {

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private val serverPublic = hex(
        "c2719aa5a7ad7437ccb5a8b104e76af8be39701256ead26cbbef40542ae313efd8c567560d1732808cef03a85abb8441" +
            "ff9ad19f56489dca909d4a66183ecb3b65b2a15c1d45a8f9ebde7e41a009d8e18d978a5df90ae31ef917ea6df2db79f1" +
            "9636fd48da33e2d768f9ec85a6b2ab584e17248212c904cbf81927e6a49587125232beacd006ba9b25a1c4f5caa10b10" +
            "2b2140f49301c5e82cccf59c5edfbe8e4c7b68feec69a9ba44168c86e1a88d2e0a86dfde5c49719c25dda32866c5a07e" +
            "7a55eb276087579f96c04b5709db0b658287f48360383332d3e3ceb104eb970810952bf061f55df5978cd7b56539b3a0" +
            "f6cb2dc53b66857f2c397fc31d6f6ae3e64a4524dae1cc04dd61d4b227e1a41befb7c36e196de9ed0a1400bd2bce5f48" +
            "8e05b601ba919e976f742d075c69651de722047e73ff9fa2f0b4f9a05dcc57dd2594d6b4317afb57f11f4fb2971b47d4" +
            "eff587d5725438aa30f867a821b55a4503af60ea695eff6ed05cf7ab3804cf1b8b7254ea73659c40817af5fa92d4babf",
    )

    private fun client() = SrpClient(
        password = "3939",
        fixedPrivateKey = hex("7c8f3b0e5d1a2c4b6e8f0a1b2c3d4e5f60718293a4b5c6d7e8f9011223344556"),
    ).apply { process(hex("a1b2c3d4e5f60718293a4b5c6d7e8f90"), serverPublic) }

    @Test
    fun `SRP public key, session key and proofs match srptools`() {
        val c = client()
        assertTrue(c.publicKey.hex().startsWith("13a7f03823a23bf0806a1f025c2d99ba"))
        assertTrue(c.publicKey.hex().endsWith("e6f1a8de31fb52b"))
        assertEquals(
            "d4a30540a43efe264a0e4d92eaf8dc8181389c5af8d4c51f0a1869cc4ad8e8886f172e26da469fdc89cb5b14dad0125c" +
                "2196ce4fdcdcafd2237e432292a62e6f",
            c.sessionKey.hex(),
        )
        assertEquals(
            "d6f0fb808c4710d1d22d0d26f91f4e8593be215f9db744b398c17fec8d4f544209e08ddc1748405f07b58ced2eaf8d6c" +
                "409c5c441cee464bf3d718c9573c8178",
            c.proof.hex(),
        )
        assertTrue(
            c.verifyServerProof(
                hex(
                    "afe54175032f7793f5f7e9236e8b1ec6350cd624fce6584bed02337cdf170c30d49d90ee3484ecddc0e7e2e36356047a" +
                        "242cfeb863b49dad0fc0248099715dcd",
                ),
            ),
        )
        assertFalse(c.verifyServerProof(ByteArray(64)))
    }

    @Test
    fun `HKDF-SHA512 matches cryptography`() {
        assertEquals(
            "0b0f2aa6d1dc6ef1ddd43d52b891173b5fc4fa5618b16e1098271e3e62c3a601",
            Hkdf.sha512(client().sessionKey, "Control-Salt", "Control-Write-Encryption-Key").hex(),
        )
    }

    @Test
    fun `TLV8 splits long values and joins them back`() {
        val long = ByteArray(384) { it.toByte() }
        val encoded = Tlv8.encode(Tlv8.STATE to byteArrayOf(3), Tlv8.PUBLIC_KEY to long)
        assertEquals(3 + 2 + 255 + 2 + 129, encoded.size)
        val decoded = Tlv8.decode(encoded)
        assertArrayEquals(byteArrayOf(3), decoded[Tlv8.STATE])
        assertArrayEquals(long, decoded[Tlv8.PUBLIC_KEY])
    }

    @Test
    fun `TLV8 encodes the transient pair-setup request exactly as the receiver accepted it`() {
        val m1 = Tlv8.encode(Tlv8.METHOD to byteArrayOf(0), Tlv8.STATE to byteArrayOf(1), Tlv8.FLAGS to byteArrayOf(0x10))
        assertEquals("000100060101130110", m1.hex())
    }

    @Test
    fun `oversized SRP server public key is rejected cleanly`() {
        val oversized = ByteArray(400) { 0x42 }
        val failure = runCatching {
            SrpClient(password = "3939").process(ByteArray(16) { 1 }, oversized)
        }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $failure", failure is IllegalArgumentException)
    }
}
