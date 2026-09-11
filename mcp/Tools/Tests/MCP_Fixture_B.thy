theory MCP_Fixture_B
  imports MCP_Fixture_A
begin

ML \<open>
val codec_name = MCP_Codec.check \<^context> ("fixture_kind", Position.none);
val codec_entry = MCP_Codec.get (Context.Proof \<^context>) codec_name;
val Fixture_Left = MCP_Codec.decode fixture_kind
  \<^context> (MCP_Codec.V_String "left");
\<^assert> (#ml_name codec_entry <> "");
\<close>

text \<open>One arm of the merge diamond: deactivates \<open>alpha\<close>. The sibling
arm (MCP_Fixture_C) keeps it active; the merge in MCP_Tools_Tests pins
activation union.\<close>

declare [[mcp_tools del: alpha]]

end
