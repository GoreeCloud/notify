# Sourced only in run-adapter.sh, after the earlier disposable adapter test.
. tests/postgres/secure-setup.sh
docker run --rm --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --secure-connection

docker run --rm --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --http-api

docker run --rm --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --delivery-consent

docker run --rm --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --connected-delivery

docker run --rm --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --device-http

docker run --rm --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --identity-api

docker run --rm --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --operations
