package dev.ragent.next.knowledge;

final class KnowledgeVectors {

	private KnowledgeVectors() {
	}

	static String literal(float[] vector) {
		StringBuilder result = new StringBuilder(vector.length * 12).append('[');
		for (int index = 0; index < vector.length; index++) {
			if (index > 0) {
				result.append(',');
			}
			result.append(Float.toString(vector[index]));
		}
		return result.append(']').toString();
	}
}
