"""CNAM and CNSS count as the sender only when the paper names them."""

import pytest

from app.issuers import resolve_issuer


def test_a_fund_is_not_renamed_to_a_state_fund_it_does_not_name():
    paper = "Caisse d'assurance maladie\n(exemple fictif)\nAvis de cotisation"
    assert resolve_issuer("CNAM", paper) is None
    assert resolve_issuer("CNSS", paper) is None


@pytest.mark.parametrize(
    "printed", ["CNAM", "Caisse Nationale d'Assurance Maladie", "الصندوق الوطني للتأمين على المرض"]
)
def test_a_state_fund_that_is_named_on_the_paper_is_kept(printed):
    assert resolve_issuer("CNAM", f"{printed}\nAvis") == "CNAM"
