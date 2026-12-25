/* SPDX-FileCopyrightText: 2026 ChibaYuki347
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * libvncclient's crypto.h over the nettle and GnuTLS this build already has,
 * in place of upstream's crypto_included.c. That file's MD5, AES and
 * Diffie-Hellman are stubs that report failure, and its random_bytes does
 * nothing, so with it Apple Remote Desktop authentication (security type 30)
 * always fails. macOS Screen Sharing offers no type this library can use
 * other than that one unless a separate VNC password is set on the Mac.
 */

#include <string.h>

#include <gnutls/gnutls.h>
#include <gnutls/crypto.h>
#include <nettle/aes.h>
#include <nettle/bignum.h>
#include <nettle/md5.h>

#include "crypto.h"
#include "d3des.h"

int hash_md5(void *out, const void *in, const size_t in_len)
{
    struct md5_ctx ctx;
    md5_init(&ctx);
    md5_update(&ctx, in_len, in);
    md5_digest(&ctx, out);
    return 1;
}

void random_bytes(void *out, size_t len)
{
    /* The interface has no way to report a failure; what is left must not be
       uninitialised memory, since callers send it. */
    if (gnutls_rnd(GNUTLS_RND_RANDOM, out, len) < 0)
        memset(out, 0, len);
}

int encrypt_rfbdes(void *out, int *out_len, const unsigned char key[8], const void *in, const size_t in_len)
{
    size_t i;
    rfbDesKey((unsigned char *)key, EN0);
    for (i = 0; i + 8 <= in_len; i += 8)
        rfbDes((unsigned char *)in + i, (unsigned char *)out + i);
    *out_len = in_len;
    return 1;
}

int decrypt_rfbdes(void *out, int *out_len, const unsigned char key[8], const void *in, const size_t in_len)
{
    size_t i;
    rfbDesKey((unsigned char *)key, DE1);
    for (i = 0; i + 8 <= in_len; i += 8)
        rfbDes((unsigned char *)in + i, (unsigned char *)out + i);
    *out_len = in_len;
    return 1;
}

int encrypt_aes128ecb(void *out, int *out_len, const unsigned char key[16], const void *in, const size_t in_len)
{
    struct aes128_ctx ctx;
    if (in_len % AES_BLOCK_SIZE != 0)
        return 0;
    aes128_set_encrypt_key(&ctx, key);
    aes128_encrypt(&ctx, in_len, out, in);
    *out_len = in_len;
    gnutls_memset(&ctx, 0, sizeof(ctx));
    return 1;
}

/* out = base^exp mod prime, as keylen big-endian bytes. The base must be in
   [2, prime-2]: the values outside it make the result independent of the
   exponent. The prime comes from the server, and mpz_powm aborts the process
   on a zero modulus, so it is checked too. */
static int dh_powm(uint8_t *out, const uint8_t *base, size_t base_len, const uint8_t *exp, const uint8_t *prime, size_t keylen)
{
    int ok = 0;
    mpz_t b, e, p, r;

    nettle_mpz_init_set_str_256_u(b, base_len, base);
    nettle_mpz_init_set_str_256_u(e, keylen, exp);
    nettle_mpz_init_set_str_256_u(p, keylen, prime);
    mpz_init(r);

    if (mpz_cmp_ui(p, 5) >= 0 && mpz_odd_p(p) && mpz_cmp_ui(b, 2) >= 0) {
        mpz_sub_ui(r, p, 2);
        if (mpz_cmp(b, r) <= 0) {
            mpz_powm(r, b, e, p);
            nettle_mpz_get_str_256(keylen, out, r);
            ok = 1;
        }
    }

    mpz_clear(b);
    mpz_clear(e);
    mpz_clear(p);
    mpz_clear(r);
    return ok;
}

int dh_generate_keypair(uint8_t *priv_out, uint8_t *pub_out, const uint8_t *gen, const size_t gen_len, const uint8_t *prime, const size_t keylen)
{
    if (keylen == 0 || gnutls_rnd(GNUTLS_RND_KEY, priv_out, keylen) < 0)
        return 0;
    return dh_powm(pub_out, gen, gen_len, priv_out, prime, keylen);
}

int dh_compute_shared_key(uint8_t *shared_out, const uint8_t *priv, const uint8_t *pub, const uint8_t *prime, const size_t keylen)
{
    if (keylen == 0)
        return 0;
    return dh_powm(shared_out, pub, keylen, priv, prime, keylen);
}
