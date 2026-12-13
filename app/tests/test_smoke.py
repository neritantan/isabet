def test_cli_imports():
    from isabet import cli

    assert callable(cli.main)
