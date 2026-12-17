Your previous response could not be parsed as a JSON value matching the required
schema.

Parser error:
{{parseError}}

Previous response:
--- BEGIN RESPONSE ---
{{failedResponse}}
--- END RESPONSE ---

Please produce a valid JSON value matching the output schema below, returned
directly and not wrapped under any key (e.g. not `{"input": ...}`). Rules:
{{rawJsonRules}}

Output schema:
{{outputSchema}}
