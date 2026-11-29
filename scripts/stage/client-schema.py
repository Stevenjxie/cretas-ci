"""Emit legacy Client Requirement and Efficiency schemas from the selected commit."""

import sys
from pathlib import Path

from sqlalchemy import create_mock_engine

from client_requirement.models import Base as ClientBase
from efficiency_recognition.database.models import Base as EfficiencyBase


def main():
    statements = []

    def record(statement, *_args, **_kwargs):
        statements.append(str(statement.compile(dialect=engine.dialect)).strip() + ";")

    engine = create_mock_engine("postgresql://", record)
    ClientBase.metadata.create_all(engine)
    EfficiencyBase.metadata.create_all(engine)
    Path(sys.argv[1]).write_text("\n".join(statements) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
