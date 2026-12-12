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
		assertEveryControlCharacterIsRejected(0x00, 0x1F);
		assertEveryControlCharacterIsRejected(0x7F, 0x9F);
	}

	@Test
	void rejectsC1ControlCharactersInContentButAllowsTabNewlineAndCarriageReturn() {
		assertThatThrownBy(() -> KnowledgeFilePolicy.validate("manual.txt",
				"synthetic\u0085content".getBytes(StandardCharsets.UTF_8)))
			.isInstanceOf(KnowledgeApiException.class)
			.extracting(exception -> ((KnowledgeApiException) exception).code())
			.isEqualTo("invalid_text");
		assertThatCode(() -> KnowledgeFilePolicy.validate("manual.txt",
				"synthetic\tcontent\nwith\rlines".getBytes(StandardCharsets.UTF_8)))
			.doesNotThrowAnyException();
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

	private static void assertEveryControlCharacterIsRejected(int first, int last) {
		for (int value = first; value <= last; value++) {
			String control = new String(Character.toChars(value));
			assertThatThrownBy(() -> KnowledgeFilePolicy.validate(
					"prefix" + control + "suffix.txt",
					"synthetic".getBytes(StandardCharsets.UTF_8)))
				.isInstanceOf(KnowledgeApiException.class)
				.extracting(exception -> ((KnowledgeApiException) exception).code())
				.isEqualTo("invalid_filename");
		}
	}

}
