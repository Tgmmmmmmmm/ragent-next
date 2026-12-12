package dev.ragent.next.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class KnowledgeFilePolicyTests {

	@Test
	void acceptsUnicodeFilenameAndNormalContentControls() {
		KnowledgeFilePolicy.ValidatedFile file = KnowledgeFilePolicy.validate("手册.md",
				"Synthetic\tcontent\nwith lines".getBytes(StandardCharsets.UTF_8));
		assertThat(file.filename()).isEqualTo("手册.md");
		assertThat(file.contentType()).isEqualTo("text/markdown");
	}

	@Test
	void rejectsEveryIsoControlCharacterInFilename() {
		for (char control : new char[] { '\n', '\r', '\t', '\u0000', '\u001b', '\u007f',
				'\u0085' }) {
			assertThatThrownBy(() -> KnowledgeFilePolicy.validate(
					"bad" + control + ".txt", "synthetic".getBytes(StandardCharsets.UTF_8)))
				.isInstanceOf(KnowledgeApiException.class)
				.extracting(exception -> ((KnowledgeApiException) exception).code())
				.isEqualTo("invalid_filename");
		}
	}

	@Test
	void rejectsIsoControlCharactersInKnowledgeBaseName() {
		assertThatThrownBy(() -> KnowledgeFilePolicy.validateName("bad\nname"))
			.isInstanceOf(KnowledgeApiException.class)
			.extracting(exception -> ((KnowledgeApiException) exception).code())
			.isEqualTo("invalid_name");
		assertThatCode(() -> KnowledgeFilePolicy.validateName("手册"))
			.doesNotThrowAnyException();
	}

}
