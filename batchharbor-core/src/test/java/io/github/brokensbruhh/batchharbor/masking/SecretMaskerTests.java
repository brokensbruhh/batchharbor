package io.github.brokensbruhh.batchharbor.masking;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class SecretMaskerTests {

	private final SecretMasker masker = new SecretMasker(List.of(" IBAN ", "", "a.b"));

	@ParameterizedTest
	@ValueSource(strings = { "password", "dbPassword", "API_TOKEN", "client-secret", "accessKey", "customerIban",
			"Authorization", "idJwt", "sessionCookie", "keystorePassphrase" })
	void recognizesSensitiveNames(String name) {
		assertThat(this.masker.isSensitive(name)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = { "date", "batch", "total", "axb" })
	void leavesOrdinaryNames(String name) {
		assertThat(this.masker.isSensitive(name)).isFalse();
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
			login failed, password=hunter2, retry        | login failed, password=******, retry
			{"apiKey": "abc def", "id": 5}               | {"apiKey": ******, "id": 5}
			jdbc:postgresql://app:p4ss@db:5432/x         | jdbc:postgresql://app:******@db:5432/x
			jdbc:mysql://db/x?user=a&password=b&ssl=true | jdbc:mysql://db/x?user=a&password=******&ssl=true
			Authorization: Bearer eyJhbGciOi.J9-x_y      | Authorization: Bearer ******
			access_token : 'q w'                         | access_token : ******
			iban=KZ123                                   | iban=******
			rejected eyJhbGciOi.eyJzdWIi.c2ln, retry      | rejected ******, retry
			unsigned eyJhbGciOi.eyJzdWIi. was sent       | unsigned ****** was sent
			Authorization: abc123, retry                 | Authorization: ******, retry
			{"Authorization":"Digest abc", "id": 5}      | {"Authorization":"Digest ******", "id": 5}
			headers {Authorization=[Basic YWJj]}         | headers {Authorization=[Basic ******]}
			Cookie: SESSION=abc; theme=dark              | Cookie: ******
			{"cookie": "SESSION=abc", "id": 5}           | {"cookie": ******, "id": 5}
			passphrase=abc jwt=x.y                       | passphrase=****** jwt=******
			ftp://app:p4/s?s@files/x                     | ftp://app:******@files/x
			ftp://app:p@ss@files/x                       | ftp://app:******@files/x
			ftp://app:1234,p@files/x                     | ftp://app:******@files/x
			ftp://app:p@[2001:db8::1]:21/x@y             | ftp://app:******@[2001:db8::1]:21/x@y
			proxy: Basic dXNlcjpwYXNz.                   | proxy: Basic ******
			Bearer supersecret is not valid              | Bearer ****** is not valid
			jdbc:oracle:thin:app/p4ss@//db:1521/x        | jdbc:oracle:thin:app/******@//db:1521/x
			{"password": "a\\"b c", "id": 5}              | {"password": ******, "id": 5}
			private_key: abc, privateKey='a b'           | private_key: ******, privateKey=******
			""")
	void hidesSecretsInText(String text, String expected) {
		assertMasked(text, expected);
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
			Authorization: Token sk_live_1 rejected                    | Authorization: ****** ****** rejected
			Authorization: id=ann, sig=0af1 rejected                   | Authorization: ****** ****** rejected
			Authorization: ****** sk_live_1 saved by 0.2.3             | Authorization: ****** ****** saved by 0.2.3
			{"authorization": "ApiKey YWJj=", "id": 5}                 | {"authorization": "******", "id": 5}
			[Authorization:"ApiKey YWJj=", Accept:"*/*"]               | [Authorization:"******", Accept:"*/*"]
			curl -H 'Proxy-Authorization: Custom abc' http://a         | curl -H 'Proxy-Authorization: ******' http://a
			{Authorization=AWS4-HMAC-SHA256 Credential=A/b, SignedHeaders=host;date, Signature=0af1} 403 | {Authorization=******} 403
			Authorization: Digest username="ann", realm="a, b", response="6629" -> 401 | Authorization: Digest ****** -> 401
			[Authorization:"Digest username="ann", response="6629"", Accept:"*/*"] | [Authorization:"Digest ******", Accept:"*/*"]
			{"Authorization":"OAuth oauth_token=\\"a\\", oauth_signature=\\"b=\\"", "id": 5} | {"Authorization":"******", "id": 5}
			Authorization: Digest username="ann", response="66         | Authorization: Digest ******
			Payment{authorization=834512, amount=10, status=DECLINED}  | Payment{authorization=******, amount=10, status=DECLINED}
			Authorization: abc Proxy-Authorization: Token def rejected | Authorization: ****** ****** Proxy-Authorization: ****** ****** rejected
			{Authorization=Digest a="b", c="d", Proxy-Authorization=Token def} | {Authorization=Digest ******, Proxy-Authorization=******}
			""")
	void hidesTheWholeAuthorizationHeader(String text, String expected) {
		assertMasked(text, expected);
	}

	/** An error is masked when it is saved and again when it is shown. */
	private void assertMasked(String text, String expected) {
		String saved = this.masker.maskText(text, List.of());
		assertThat(saved).isEqualTo(expected);
		assertThat(this.masker.maskText(saved, List.of())).isEqualTo(expected);
	}

	@Test
	void hidesOnlyTheLineOfTheHeader() {
		assertMasked("Authorization: abc\nAccept: json\nAuthorization:\nHost: a",
				"Authorization: ******\nAccept: json\nAuthorization:\nHost: a");
	}

	/** Jobs often read a file by a link that works for a few hours. */
	@ParameterizedTest
	@CsvSource(delimiter = '|', textBlock = """
			403 for URL: https://a.blob.core.windows.net/f.csv?sp=r&sig=a%2Fb%3D | a%2Fb%3D
			https://b.s3.amazonaws.com/f.csv?X-Amz-SignedHeaders=host&X-Amz-Signature=0af1 | 0af1
			https://storage.googleapis.com/b/f.csv?X-Goog-Signature=0af1&x=1 | 0af1
			GET "https://maps.example.com/x?key=AIzaSy&q=5": 400 | AIzaSy
			AccountName=a;AccountKey=0af1==;EndpointSuffix=x | 0af1==
			Endpoint=sb://a/;SharedAccessKeyName=Root;SharedAccessKey=0af1= | 0af1=
			""")
	void hidesKeysInLinksAndConnectionStrings(String text, String secret) {
		assertMasked(text, text.replace(secret, "******"));
	}

	@ParameterizedTest
	@ValueSource(strings = { "duplicate key: 5", "Payment 31200 has no IBAN", "http://host:8080/a@b", "http://host:8080?to=a@b",
			"jdbc:postgresql://a:5432,b:5432/x?user=me@corp", "class com.acme.eyJob.Step.run",
			"http://[2001:db8::1]:8080/a@b", "jdbc:postgresql://[::1]:5432,[::2]:5432/x?user=me@corp",
			"Basic authentication failed", "Bearer authorization header is missing", "Use Bearer authentication.",
			"basic constraints check failed: this is not a CA certificate",
			"Duplicate entry 'x' for key 'PRIMARY'", "token expired", "Row 5: key=7", "jdbc:oracle:thin:@//db:1521/x?user=a@b",
			"https://example.com/a?signed=1&author=b", "401: Authorization header is missing" })
	void keepsUsefulText(String text) {
		assertThat(this.masker.maskText(text, List.of())).isEqualTo(text);
	}

	/** A temporary password of Amazon RDS has more than a thousand characters. */
	@Test
	void hidesALongPassword() {
		String password = "db.example.com:3306/?Action=connect&X-Amz-Security-Token=" + "a1%2F".repeat(300);
		assertMasked("jdbc:mysql://app:" + password + "@db/x", "jdbc:mysql://app:******@db/x");
	}

	@Test
	void hidesKnownValuesButNotVeryShortOnes() {
		assertThat(this.masker.maskText("user s3cr3t$1 rejected 12 times", List.of("s3cr3t$1", "12")))
			.isEqualTo("user ****** rejected 12 times");
		assertThat(this.masker.maskText("user abcd-1234 rejected", List.of("abcd", "abcd-1234")))
			.isEqualTo("user ****** rejected");
		assertThat(this.masker.maskText(null, List.of())).isNull();
	}

	@Test
	void longTextsDoNotSlowItDown() {
		for (String part : List.of("password", "://", "a", "token = ", "://a:", "\"", "bearer ", "eyJ", "eyJaaaaa.",
				"authorization: ", "cookie=a; ", ";", "://a:b/", "://a:b@", "jdbc:oracle:a:b/c@", "&a-key", "?key=",
				"password=\"\\", "\\\"", "authorization: a b=\"c\", ", "authorization: a b=\"", "authorization:a")) {
			assertTimeoutPreemptively(Duration.ofSeconds(2),
					() -> assertThatNoException().isThrownBy(() -> this.masker.maskText(part.repeat(2500), List.of())));
		}
	}

}
